package com.shoppingagent.product;

import com.shoppingagent.audit.AuditAction;
import com.shoppingagent.audit.AuditLogService;
import com.shoppingagent.product.dto.*;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.ProductPriceHistory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

@Slf4j
@Service
public class PriceHistoryService {

    public static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    public record PersistedAutoSyncSummary(
            LocalDate recordedDate,
            int syncedProductCount,
            int totalActiveTargets,
            LocalDateTime lastRecordedAt
    ) {}

    private static final Set<String> ALLOWED_SOURCES = Set.of(
            "AUTO_SYNC", "ADMIN_MANUAL", "EXCEL_IMPORT", "INITIAL"
    );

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

    private final ProductRepository productRepository;
    private final ProductPriceHistoryRepository priceHistoryRepository;
    private final CacheManager cacheManager;
    private final AuditLogService auditLogService;

    @Autowired
    public PriceHistoryService(ProductRepository productRepository,
                               ProductPriceHistoryRepository priceHistoryRepository,
                               @Autowired(required = false) CacheManager cacheManager,
                               @Autowired(required = false) AuditLogService auditLogService) {
        this.productRepository = productRepository;
        this.priceHistoryRepository = priceHistoryRepository;
        this.cacheManager = cacheManager;
        this.auditLogService = auditLogService;
    }

    public static Long normalizeOriginalPrice(Long price, Long originalPrice) {
        if (originalPrice == null || price == null || originalPrice <= price || originalPrice <= 0) {
            return null;
        }
        return originalPrice;
    }

    public static Integer computeDiscountPercent(Long price, Long originalPrice) {
        Long normalized = normalizeOriginalPrice(price, originalPrice);
        if (normalized == null) {
            return null;
        }
        int pct = (int) Math.round(((double) (normalized - price) / normalized) * 100.0);
        return Math.max(1, Math.min(99, pct));
    }

    @Transactional
    public void recordDailySnapshot(Product product, String source, String note) {
        if (product == null || product.getId() == null || product.getPrice() == null || product.getPrice() <= 0) {
            return;
        }
        LocalDate today = LocalDate.now(VN_ZONE);
        LocalDateTime now = LocalDateTime.now(VN_ZONE);
        String cleanSource = sanitizeSource(source);
        String cleanNote = trimNote(note);
        Long normalizedOriginal = normalizeOriginalPrice(product.getPrice(), product.getOriginalPrice());

        ProductPriceHistory entry = priceHistoryRepository
                .findByProductIdAndRecordedDate(product.getId(), today)
                .orElseGet(() -> ProductPriceHistory.builder()
                        .product(product)
                        .recordedDate(today)
                        .build());

        entry.setPrice(product.getPrice());
        entry.setOriginalPrice(normalizedOriginal);
        entry.setSource(cleanSource);
        if (cleanNote != null) {
            entry.setNote(cleanNote);
        }
        entry.setRecordedAt(now);

        priceHistoryRepository.save(entry);
    }

    @Transactional(readOnly = true)
    public ProductPriceHistoryDTO getPriceHistory(Long productId, int days, boolean includeInactive) {
        int safeDays = Math.min(Math.max(days, 7), 365);
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ProductNotFoundException(productId));

        if (!includeInactive && Boolean.FALSE.equals(product.getIsActive())) {
            throw new ProductNotFoundException(productId);
        }

        LocalDate today = LocalDate.now(VN_ZONE);
        LocalDate fromDate = today.minusDays(safeDays - 1L);

        List<ProductPriceHistory> rows = priceHistoryRepository
                .findByProductIdAndRecordedDateGreaterThanEqualOrderByRecordedDateAsc(productId, fromDate);

        List<PriceHistoryPointDTO> points = new ArrayList<>();
        if (rows.isEmpty()) {
            LocalDate fallbackDate = product.getPriceUpdatedAt() != null
                    ? product.getPriceUpdatedAt().toLocalDate()
                    : today;
            points.add(PriceHistoryPointDTO.builder()
                    .date(fallbackDate)
                    .price(product.getPrice())
                    .originalPrice(normalizeOriginalPrice(product.getPrice(), product.getOriginalPrice()))
                    .discountPercent(product.getDiscountPercent())
                    .source("CURRENT")
                    .note("Giá hiện tại")
                    .build());
        } else {
            for (ProductPriceHistory row : rows) {
                points.add(PriceHistoryPointDTO.builder()
                        .date(row.getRecordedDate())
                        .price(row.getPrice())
                        .originalPrice(normalizeOriginalPrice(row.getPrice(), row.getOriginalPrice()))
                        .discountPercent(computeDiscountPercent(row.getPrice(), row.getOriginalPrice()))
                        .source(row.getSource())
                        .note(row.getNote())
                        .build());
            }
        }

        long lowest = Long.MAX_VALUE;
        long highest = Long.MIN_VALUE;
        long sum = 0L;
        int count = 0;

        for (PriceHistoryPointDTO pt : points) {
            if (pt.getPrice() != null && pt.getPrice() > 0) {
                lowest = Math.min(lowest, pt.getPrice());
                highest = Math.max(highest, pt.getPrice());
                sum += pt.getPrice();
                count++;
            }
        }

        Long currentPrice = product.getPrice();
        if (count == 0) {
            lowest = currentPrice != null ? currentPrice : 0L;
            highest = lowest;
            sum = lowest;
            count = 1;
        }
        long average = Math.round((double) sum / count);

        Long previousPrice = null;
        Long priceChange = 0L;
        Double priceChangePercent = 0.0;

        if (points.size() >= 2) {
            PriceHistoryPointDTO prev = points.get(points.size() - 2);
            PriceHistoryPointDTO latest = points.get(points.size() - 1);
            if (prev.getPrice() != null && latest.getPrice() != null) {
                previousPrice = prev.getPrice();
                priceChange = latest.getPrice() - prev.getPrice();
                if (prev.getPrice() > 0) {
                    priceChangePercent = Math.round(((double) priceChange / prev.getPrice()) * 1000.0) / 10.0;
                }
            }
        }

        boolean isLowestInPeriod = currentPrice != null && currentPrice <= lowest;

        return ProductPriceHistoryDTO.builder()
                .productId(product.getId())
                .productName(product.getName())
                .currentPrice(currentPrice)
                .originalPrice(normalizeOriginalPrice(currentPrice, product.getOriginalPrice()))
                .discountPercent(product.getDiscountPercent())
                .priceUpdatedAt(product.getPriceUpdatedAt())
                .lowestPrice(lowest)
                .highestPrice(highest)
                .averagePrice(average)
                .previousPrice(previousPrice)
                .priceChange(priceChange)
                .priceChangePercent(priceChangePercent)
                .isLowestInPeriod(isLowestInPeriod)
                .days(safeDays)
                .points(points)
                .build();
    }

    @Transactional(readOnly = true)
    public List<PriceSyncTargetDTO> getPriceSyncTargets() {
        return productRepository.findActiveWithProductUrl().stream()
                .filter(p -> RetailPriceFetcherService.isAllowedRetailUrl(p.getProductUrl()))
                .map(p -> PriceSyncTargetDTO.builder()
                        .id(p.getId())
                        .sku(p.getSku())
                        .name(p.getName())
                        .price(p.getPrice())
                        .originalPrice(p.getOriginalPrice())
                        .productUrl(p.getProductUrl())
                        .priceUpdatedAt(p.getPriceUpdatedAt())
                        .build())
                .toList();
    }

    @Transactional(readOnly = true)
    public Optional<PersistedAutoSyncSummary> getLastPersistedAutoSyncSummary() {
        Optional<LocalDate> latestDateOpt = priceHistoryRepository.findLatestRecordedDateBySource("AUTO_SYNC");
        if (latestDateOpt.isEmpty()) {
            return Optional.empty();
        }
        LocalDate latestDate = latestDateOpt.get();
        List<Object[]> rows = priceHistoryRepository.summarizeBySourceAndDate("AUTO_SYNC", latestDate);
        if (rows == null || rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] row = rows.get(0);
        if (row == null || row.length < 2 || row[0] == null) {
            return Optional.empty();
        }
        int syncedCount = ((Number) row[0]).intValue();
        if (syncedCount <= 0) {
            return Optional.empty();
        }
        LocalDateTime lastRecordedAt = (LocalDateTime) row[1];
        int totalTargets = Math.max(getPriceSyncTargets().size(), syncedCount);
        return Optional.of(new PersistedAutoSyncSummary(latestDate, syncedCount, totalTargets, lastRecordedAt));
    }

    @Transactional
    public BatchPriceSyncResultDTO batchSyncPrices(BatchPriceSyncRequest request) {
        LocalDateTime now = LocalDateTime.now(VN_ZONE);
        String source = sanitizeSource(request.getSource());
        List<PriceSyncItemRequest> items = request.getItems() != null ? request.getItems() : Collections.emptyList();

        BatchPriceSyncResultDTO result = BatchPriceSyncResultDTO.builder()
                .totalReceived(items.size())
                .syncedAt(now)
                .build();

        for (PriceSyncItemRequest item : items) {
            if (item == null || item.getPrice() == null || item.getPrice() < 1000L) {
                result.setErrorCount(result.getErrorCount() + 1);
                result.getErrors().add("Mục cập nhật giá không hợp lệ (giá tối thiểu 1.000 VNĐ).");
                continue;
            }

            Optional<Product> productOpt = resolveProduct(item);
            if (productOpt.isEmpty()) {
                result.setNotFoundCount(result.getNotFoundCount() + 1);
                result.getErrors().add("Không tìm thấy sản phẩm (id=" + item.getProductId() + ", sku=" + item.getSku() + ").");
                continue;
            }

            Product product = productOpt.get();
            Long existingPrice = product.getPrice();
            Long existingOriginalPrice = product.getOriginalPrice();
            Long newPrice = item.getPrice();

            if (!Boolean.TRUE.equals(request.getAllowLargeDrop()) && existingPrice != null && existingPrice > 0) {
                if (newPrice < Math.round(existingPrice * 0.30) || newPrice > existingPrice * 3L) {
                    result.setSkippedAnomalyCount(result.getSkippedAnomalyCount() + 1);
                    result.getWarnings().add(String.format(
                            "Bỏ qua SP #%d (%s): biến động giá bất thường (%d -> %d VNĐ). Bật allowLargeDrop=true nếu muốn ghi đè.",
                            product.getId(), product.getName(), existingPrice, newPrice
                    ));
                    continue;
                }
            }

            Long resolvedOriginalPrice;
            if (item.getOriginalPrice() != null) {
                resolvedOriginalPrice = normalizeOriginalPrice(newPrice, item.getOriginalPrice());
            } else {
                resolvedOriginalPrice = normalizeOriginalPrice(newPrice, existingOriginalPrice);
            }

            boolean changed = !Objects.equals(existingPrice, newPrice)
                    || !Objects.equals(existingOriginalPrice, resolvedOriginalPrice);

            product.setPrice(newPrice);
            product.setOriginalPrice(resolvedOriginalPrice);
            product.setPriceUpdatedAt(now);
            Product saved = productRepository.save(product);

            recordDailySnapshot(saved, source, item.getNote());

            if (changed) {
                result.setUpdatedCount(result.getUpdatedCount() + 1);
            } else {
                result.setUnchangedCount(result.getUnchangedCount() + 1);
            }
        }

        evictProductCaches();

        if (auditLogService != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("source", source);
            details.put("totalReceived", result.getTotalReceived());
            details.put("updatedCount", result.getUpdatedCount());
            details.put("unchangedCount", result.getUnchangedCount());
            details.put("skippedAnomalyCount", result.getSkippedAnomalyCount());
            details.put("notFoundCount", result.getNotFoundCount());
            details.put("errorCount", result.getErrorCount());
            auditLogService.log(
                    AuditAction.PRODUCT_PRICE_SYNC,
                    "PRODUCT",
                    null,
                    String.format("Đồng bộ giá theo ngày (%s): %d cập nhật, %d giữ nguyên, %d cảnh báo bất thường",
                            source, result.getUpdatedCount(), result.getUnchangedCount(), result.getSkippedAnomalyCount()),
                    details
            );
        }

        return result;
    }

    @Transactional
    public int deactivateDiscontinuedProducts(Map<Long, String> discontinuedReasons) {
        if (discontinuedReasons == null || discontinuedReasons.isEmpty()) {
            return 0;
        }
        List<Product> candidates = productRepository.findAllById(discontinuedReasons.keySet());
        List<Product> toSave = new ArrayList<>();
        List<Map<String, Object>> deactivatedDetails = new ArrayList<>();
        for (Product product : candidates) {
            if (!Boolean.FALSE.equals(product.getIsActive())) {
                product.setIsActive(false);
                toSave.add(product);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", product.getId());
                item.put("name", product.getName());
                item.put("reason", discontinuedReasons.getOrDefault(product.getId(), "Ngừng kinh doanh trên trang nguồn"));
                deactivatedDetails.add(item);
            }
        }
        if (toSave.isEmpty()) {
            return 0;
        }

        productRepository.saveAll(toSave);
        evictProductCaches();

        if (auditLogService != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("source", "AUTO_SYNC");
            details.put("deactivatedCount", toSave.size());
            details.put("products", deactivatedDetails);
            auditLogService.log(
                    AuditAction.PRODUCT_BULK_DEACTIVATE,
                    "PRODUCT",
                    null,
                    "Tự động ẩn " + toSave.size() + " sản phẩm ngừng kinh doanh từ trang nguồn",
                    details
            );
        }

        log.info("[PriceHistory] Auto-deactivated {} discontinued products: {}", toSave.size(),
                toSave.stream().map(Product::getId).toList());
        return toSave.size();
    }

    private Optional<Product> resolveProduct(PriceSyncItemRequest item) {
        if (item.getProductId() != null) {
            Optional<Product> byId = productRepository.findById(item.getProductId());
            if (byId.isPresent()) {
                return byId;
            }
        }
        if (item.getSku() != null && !item.getSku().isBlank()) {
            return productRepository.findBySku(item.getSku().trim());
        }
        return Optional.empty();
    }

    private String sanitizeSource(String source) {
        if (source == null || source.isBlank()) {
            return "AUTO_SYNC";
        }
        String normalized = source.trim().toUpperCase(Locale.ROOT);
        return ALLOWED_SOURCES.contains(normalized) ? normalized : "AUTO_SYNC";
    }

    private String trimNote(String note) {
        if (note == null || note.isBlank()) {
            return null;
        }
        String clean = note.trim();
        return clean.length() > 255 ? clean.substring(0, 255) : clean;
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
            log.warn("[PriceHistory] Failed to evict caches after price sync: {}", ex.getMessage());
        }
    }
}
