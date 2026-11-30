package com.shoppingagent.product;

import com.shoppingagent.audit.AuditAction;
import com.shoppingagent.audit.AuditLogService;
import com.shoppingagent.product.dto.ProductOfferDTO;
import com.shoppingagent.product.dto.ProductOfferRequest;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.ProductOffer;
import com.shoppingagent.shared.security.UrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
public class ProductOfferService {

    private static final List<String> PRODUCT_CACHES = List.of(
            "featuredProducts",
            "productCatalog",
            "categories",
            "categoryFacets",
            "productDetails",
            "queryCriteria",
            "adminSystemStats",
            "adminDashboardStats"
    );

    private final ProductOfferRepository productOfferRepository;
    private final ProductRepository productRepository;
    private final PriceHistoryService priceHistoryService;
    private final AuditLogService auditLogService;
    private final CacheManager cacheManager;

    @Autowired
    public ProductOfferService(
            ProductOfferRepository productOfferRepository,
            ProductRepository productRepository,
            @Autowired(required = false) PriceHistoryService priceHistoryService,
            @Autowired(required = false) AuditLogService auditLogService,
            @Autowired(required = false) CacheManager cacheManager) {
        this.productOfferRepository = productOfferRepository;
        this.productRepository = productRepository;
        this.priceHistoryService = priceHistoryService;
        this.auditLogService = auditLogService;
        this.cacheManager = cacheManager;
    }

    @Transactional(readOnly = true)
    public List<ProductOfferDTO> getOffersForProduct(Long productId, boolean includeInactive) {
        List<ProductOffer> offers = includeInactive
                ? productOfferRepository.findByProductIdOrderByIsActiveDescInStockDescPriceAsc(productId)
                : productOfferRepository.findByProductIdAndIsActiveTrueOrderByInStockDescPriceAsc(productId);
        return toOfferDTOs(offers);
    }

    @Transactional(readOnly = true)
    public Map<Long, Integer> getActiveOfferCountMap(List<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, Integer> map = new HashMap<>();
        try {
            List<Object[]> rows = productOfferRepository.countActiveOffersByProductIds(productIds);
            if (rows != null) {
                for (Object[] row : rows) {
                    if (row != null && row.length >= 2 && row[0] instanceof Number pid && row[1] instanceof Number cnt) {
                        map.put(pid.longValue(), cnt.intValue());
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("[ProductOffer] Unable to count active offers: {}", ex.getMessage());
        }
        return map;
    }

    @Transactional
    public ProductOfferDTO createOffer(Long productId, ProductOfferRequest request) {
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ProductNotFoundException(productId));

        if (request == null || request.getProductUrl() == null || request.getProductUrl().isBlank()) {
            throw new IllegalArgumentException("Đường dẫn sản phẩm tại nơi bán không được để trống.");
        }
        String cleanUrl = request.getProductUrl().trim();
        UrlValidator.validateOptionalHttpUrl(cleanUrl, "productUrl");

        if (request.getPrice() == null || request.getPrice() < 1000L) {
            throw new IllegalArgumentException("Giá bán phải từ 1.000 VNĐ trở lên.");
        }

        Optional<ProductOffer> existing = productOfferRepository.findByProductUrl(cleanUrl);
        if (existing.isPresent()) {
            ProductOffer existingOffer = existing.get();
            if (!Objects.equals(existingOffer.getProduct().getId(), productId)) {
                throw new IllegalArgumentException(
                        "Đường dẫn này đã được gắn cho sản phẩm khác (#" + existingOffer.getProduct().getId() + ").");
            }
            return updateOffer(productId, existingOffer.getId(), request);
        }

        RetailPriceFetcherService.RetailerInfo detected = RetailPriceFetcherService.detectRetailer(cleanUrl);
        String retailerCode = hasText(request.getRetailerCode()) ? request.getRetailerCode().trim().toUpperCase(Locale.ROOT) : detected.code();
        String retailerName = hasText(request.getRetailerName()) ? request.getRetailerName().trim() : detected.name();
        Long normalizedOriginal = PriceHistoryService.normalizeOriginalPrice(request.getPrice(), request.getOriginalPrice());

        ProductOffer offer = ProductOffer.builder()
                .product(product)
                .retailerCode(retailerCode)
                .retailerName(retailerName)
                .productUrl(cleanUrl)
                .retailerSku(hasText(request.getRetailerSku()) ? request.getRetailerSku().trim() : null)
                .price(request.getPrice())
                .originalPrice(normalizedOriginal)
                .inStock(request.getInStock() != null ? request.getInStock() : Boolean.TRUE)
                .isActive(request.getIsActive() != null ? request.getIsActive() : Boolean.TRUE)
                .lastSyncedAt(LocalDateTime.now(PriceHistoryService.VN_ZONE))
                .lastSyncNote("Thêm nơi bán thủ công bởi Quản trị viên")
                .build();

        ProductOffer saved = productOfferRepository.save(offer);
        recomputeProductBestPrice(product, "ADMIN_MANUAL", "Cập nhật giá tốt nhất từ " + retailerName);

        if (auditLogService != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("offerId", saved.getId());
            details.put("retailerCode", saved.getRetailerCode());
            details.put("price", saved.getPrice());
            details.put("productUrl", saved.getProductUrl());
            auditLogService.log(AuditAction.PRODUCT_UPDATE, "PRODUCT", productId,
                    "Thêm nơi bán " + retailerName + " cho SP #" + productId, details);
        }

        return getOffersForProduct(productId, true).stream()
                .filter(o -> Objects.equals(o.getId(), saved.getId()))
                .findFirst()
                .orElseGet(() -> toSingleDTO(saved, false));
    }

    @Transactional
    public ProductOfferDTO updateOffer(Long productId, Long offerId, ProductOfferRequest request) {
        ProductOffer offer = productOfferRepository.findById(offerId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy nơi bán #" + offerId));
        if (!Objects.equals(offer.getProduct().getId(), productId)) {
            throw new IllegalArgumentException("Nơi bán #" + offerId + " không thuộc sản phẩm #" + productId);
        }

        if (hasText(request.getProductUrl())) {
            String cleanUrl = request.getProductUrl().trim();
            UrlValidator.validateOptionalHttpUrl(cleanUrl, "productUrl");
            offer.setProductUrl(cleanUrl);
            if (!hasText(request.getRetailerCode()) || !hasText(request.getRetailerName())) {
                RetailPriceFetcherService.RetailerInfo detected = RetailPriceFetcherService.detectRetailer(cleanUrl);
                if (!hasText(request.getRetailerCode())) offer.setRetailerCode(detected.code());
                if (!hasText(request.getRetailerName())) offer.setRetailerName(detected.name());
            }
        }
        if (hasText(request.getRetailerCode())) {
            offer.setRetailerCode(request.getRetailerCode().trim().toUpperCase(Locale.ROOT));
        }
        if (hasText(request.getRetailerName())) {
            offer.setRetailerName(request.getRetailerName().trim());
        }
        if (request.getRetailerSku() != null) {
            offer.setRetailerSku(hasText(request.getRetailerSku()) ? request.getRetailerSku().trim() : null);
        }
        if (request.getPrice() != null) {
            if (request.getPrice() < 1000L) {
                throw new IllegalArgumentException("Giá bán phải từ 1.000 VNĐ trở lên.");
            }
            offer.setPrice(request.getPrice());
        }
        if (request.getOriginalPrice() != null) {
            offer.setOriginalPrice(PriceHistoryService.normalizeOriginalPrice(offer.getPrice(), request.getOriginalPrice()));
        } else {
            offer.setOriginalPrice(PriceHistoryService.normalizeOriginalPrice(offer.getPrice(), offer.getOriginalPrice()));
        }
        if (request.getInStock() != null) {
            offer.setInStock(request.getInStock());
        }
        if (request.getIsActive() != null) {
            offer.setIsActive(request.getIsActive());
        }
        offer.setLastSyncedAt(LocalDateTime.now(PriceHistoryService.VN_ZONE));
        offer.setLastSyncNote("Cập nhật nơi bán bởi Quản trị viên");

        ProductOffer saved = productOfferRepository.save(offer);
        recomputeProductBestPrice(saved.getProduct(), "ADMIN_MANUAL", "Cập nhật giá từ " + saved.getRetailerName());

        return getOffersForProduct(productId, true).stream()
                .filter(o -> Objects.equals(o.getId(), saved.getId()))
                .findFirst()
                .orElseGet(() -> toSingleDTO(saved, false));
    }

    @Transactional
    public void deleteOffer(Long productId, Long offerId) {
        ProductOffer offer = productOfferRepository.findById(offerId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy nơi bán #" + offerId));
        if (!Objects.equals(offer.getProduct().getId(), productId)) {
            throw new IllegalArgumentException("Nơi bán #" + offerId + " không thuộc sản phẩm #" + productId);
        }
        Product product = offer.getProduct();
        String retailerName = offer.getRetailerName();
        productOfferRepository.delete(offer);
        productOfferRepository.flush();

        recomputeProductBestPrice(product, "ADMIN_MANUAL", "Xóa nơi bán " + retailerName);

        if (auditLogService != null) {
            auditLogService.log(AuditAction.PRODUCT_UPDATE, "PRODUCT", productId,
                    "Xóa nơi bán " + retailerName + " (#" + offerId + ") khỏi SP #" + productId,
                    Map.of("offerId", offerId, "retailerName", retailerName));
        }
    }

    @Transactional
    public void ensureInitialOfferFromProduct(Product product) {
        if (product == null || product.getId() == null || !hasText(product.getProductUrl())
                || product.getPrice() == null || product.getPrice() < 1000L) {
            return;
        }
        String cleanUrl = product.getProductUrl().trim();
        Optional<ProductOffer> existing = productOfferRepository.findByProductUrl(cleanUrl);
        if (existing.isPresent()) {
            ProductOffer offer = existing.get();
            if (Objects.equals(offer.getProduct().getId(), product.getId())) {
                offer.setPrice(product.getPrice());
                offer.setOriginalPrice(PriceHistoryService.normalizeOriginalPrice(product.getPrice(), product.getOriginalPrice()));
                offer.setLastSyncedAt(product.getPriceUpdatedAt() != null
                        ? product.getPriceUpdatedAt()
                        : LocalDateTime.now(PriceHistoryService.VN_ZONE));
                productOfferRepository.save(offer);
            }
            return;
        }

        RetailPriceFetcherService.RetailerInfo info = RetailPriceFetcherService.detectRetailer(cleanUrl);
        ProductOffer created = ProductOffer.builder()
                .product(product)
                .retailerCode(info.code())
                .retailerName(info.name())
                .productUrl(cleanUrl)
                .retailerSku(product.getSku())
                .price(product.getPrice())
                .originalPrice(PriceHistoryService.normalizeOriginalPrice(product.getPrice(), product.getOriginalPrice()))
                .inStock((product.getStockQuantity() == null || product.getStockQuantity() > 0))
                .isActive(!Boolean.FALSE.equals(product.getIsActive()))
                .lastSyncedAt(product.getPriceUpdatedAt() != null
                        ? product.getPriceUpdatedAt()
                        : LocalDateTime.now(PriceHistoryService.VN_ZONE))
                .lastSyncNote("Đồng bộ từ thông tin sản phẩm gốc")
                .build();
        productOfferRepository.save(created);
    }

    /**
     * Chọn giá tốt nhất từ danh sách nơi bán còn hoạt động để cập nhật lên bảng products.
     * Chỉ chuyển product.isActive = false khi tất cả nơi bán của sản phẩm đã ngừng kinh doanh.
     */
    @Transactional
    public boolean recomputeProductBestPrice(Product product, String historySource, String historyNote) {
        if (product == null || product.getId() == null) {
            return false;
        }
        List<ProductOffer> allOffers = productOfferRepository.findByProductIdOrderByIsActiveDescInStockDescPriceAsc(product.getId());
        if (allOffers == null || allOffers.isEmpty()) {
            evictProductCaches();
            return false;
        }

        List<ProductOffer> activeOffers = allOffers.stream()
                .filter(o -> Boolean.TRUE.equals(o.getIsActive()) && o.getPrice() != null && o.getPrice() >= 1000L)
                .toList();

        if (activeOffers.isEmpty()) {
            boolean changed = !Boolean.FALSE.equals(product.getIsActive());
            product.setIsActive(false);
            productRepository.save(product);
            evictProductCaches();
            return changed;
        }

        ProductOffer bestOffer = activeOffers.stream()
                .filter(o -> Boolean.TRUE.equals(o.getInStock()))
                .min(Comparator.comparing(ProductOffer::getPrice))
                .orElseGet(() -> activeOffers.stream()
                        .min(Comparator.comparing(ProductOffer::getPrice))
                        .orElse(activeOffers.get(0)));

        Long normalizedOrig = PriceHistoryService.normalizeOriginalPrice(bestOffer.getPrice(), bestOffer.getOriginalPrice());
        boolean priceChanged = !Objects.equals(product.getPrice(), bestOffer.getPrice())
                || !Objects.equals(product.getOriginalPrice(), normalizedOrig)
                || Boolean.FALSE.equals(product.getIsActive());

        product.setPrice(bestOffer.getPrice());
        product.setOriginalPrice(normalizedOrig);
        product.setProductUrl(bestOffer.getProductUrl());
        product.setPriceUpdatedAt(bestOffer.getLastSyncedAt() != null
                ? bestOffer.getLastSyncedAt()
                : LocalDateTime.now(PriceHistoryService.VN_ZONE));
        product.setIsActive(true);
        if ((product.getStockQuantity() == null || product.getStockQuantity() <= 0)
                && activeOffers.stream().anyMatch(o -> Boolean.TRUE.equals(o.getInStock()))) {
            product.setStockQuantity(20);
        }

        Product saved = productRepository.save(product);
        if (priceHistoryService != null) {
            String note = hasText(historyNote)
                    ? historyNote
                    : "Giá tốt nhất tại " + bestOffer.getRetailerName();
            priceHistoryService.recordDailySnapshot(saved, historySource, note);
        }
        evictProductCaches();
        return priceChanged;
    }

    public List<ProductOfferDTO> toOfferDTOs(List<ProductOffer> offers) {
        if (offers == null || offers.isEmpty()) {
            return Collections.emptyList();
        }
        Long bestOfferId = offers.stream()
                .filter(o -> Boolean.TRUE.equals(o.getIsActive()) && Boolean.TRUE.equals(o.getInStock()) && o.getPrice() != null)
                .min(Comparator.comparing(ProductOffer::getPrice))
                .map(ProductOffer::getId)
                .orElseGet(() -> offers.stream()
                        .filter(o -> Boolean.TRUE.equals(o.getIsActive()) && o.getPrice() != null)
                        .min(Comparator.comparing(ProductOffer::getPrice))
                        .map(ProductOffer::getId)
                        .orElse(null));

        return offers.stream()
                .map(o -> toSingleDTO(o, Objects.equals(o.getId(), bestOfferId)))
                .collect(Collectors.toList());
    }

    public ProductOfferDTO toSingleDTO(ProductOffer o, boolean bestPrice) {
        Long normOrig = PriceHistoryService.normalizeOriginalPrice(o.getPrice(), o.getOriginalPrice());
        return ProductOfferDTO.builder()
                .id(o.getId())
                .productId(o.getProduct() != null ? o.getProduct().getId() : null)
                .retailerCode(o.getRetailerCode())
                .retailerName(o.getRetailerName())
                .productUrl(o.getProductUrl())
                .retailerSku(o.getRetailerSku())
                .price(o.getPrice())
                .originalPrice(normOrig)
                .discountPercent(PriceHistoryService.computeDiscountPercent(o.getPrice(), normOrig))
                .inStock(o.getInStock())
                .isActive(o.getIsActive())
                .lastSyncedAt(o.getLastSyncedAt())
                .lastSyncNote(o.getLastSyncNote())
                .bestPrice(bestPrice)
                .build();
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private void evictProductCaches() {
        if (cacheManager == null) {
            return;
        }
        try {
            for (String cacheName : PRODUCT_CACHES) {
                var cache = cacheManager.getCache(cacheName);
                if (cache != null) {
                    cache.clear();
                }
            }
        } catch (Exception ex) {
            log.warn("[ProductOffer] Failed to evict caches: {}", ex.getMessage());
        }
    }
}
