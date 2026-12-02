package com.shoppingagent.product;

import com.shoppingagent.audit.AuditLogService;
import com.shoppingagent.product.dto.ProductOfferDTO;
import com.shoppingagent.product.dto.ProductOfferRequest;
import com.shoppingagent.shared.entity.Category;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.ProductOffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProductOfferService — Quản lý nơi bán & tự chọn giá tốt nhất")
class ProductOfferServiceTest {

    @Mock
    private ProductOfferRepository productOfferRepository;
    @Mock
    private ProductRepository productRepository;
    @Mock
    private PriceHistoryService priceHistoryService;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private CacheManager cacheManager;
    @Mock
    private Cache mockCache;

    private ProductOfferService service;
    private Product sampleProduct;

    @BeforeEach
    void setUp() {
        service = new ProductOfferService(
                productOfferRepository,
                productRepository,
                priceHistoryService,
                auditLogService,
                cacheManager
        );
        sampleProduct = Product.builder()
                .id(100L)
                .category(Category.builder().id(1).code("phone").name("Điện thoại").build())
                .sku("TGDD-IP16")
                .name("iPhone 16 Pro Max 256GB")
                .brand("iPhone")
                .price(30_990_000L)
                .originalPrice(34_990_000L)
                .stockQuantity(15)
                .isActive(true)
                .productUrl("https://www.thegioididong.com/dtdd/iphone-16-pro-max")
                .build();
    }

    @Test
    @DisplayName("recomputeProductBestPrice: ưu tiên nơi bán còn hàng có giá thấp nhất & ghi lịch sử")
    void shouldSelectCheapestInStockOfferAsBestPrice() {
        ProductOffer outOfStockCheaper = ProductOffer.builder()
                .id(1L).product(sampleProduct).retailerCode("CELLPHONES").retailerName("CellphoneS")
                .productUrl("https://cellphones.com.vn/iphone-16-pro-max.html")
                .price(28_990_000L).inStock(false).isActive(true).build();
        ProductOffer inStockFpt = ProductOffer.builder()
                .id(2L).product(sampleProduct).retailerCode("FPTSHOP").retailerName("FPT Shop")
                .productUrl("https://fptshop.com.vn/dien-thoai/iphone-16-pro-max")
                .price(29_490_000L).originalPrice(34_990_000L).inStock(true).isActive(true).build();
        ProductOffer inStockTgdd = ProductOffer.builder()
                .id(3L).product(sampleProduct).retailerCode("TGDD").retailerName("Thế Giới Di Động")
                .productUrl("https://www.thegioididong.com/dtdd/iphone-16-pro-max")
                .price(30_990_000L).inStock(true).isActive(true).build();

        when(productOfferRepository.findByProductIdOrderByIsActiveDescInStockDescPriceAsc(100L))
                .thenReturn(List.of(inStockFpt, inStockTgdd, outOfStockCheaper));
        when(productRepository.save(any(Product.class))).thenAnswer(inv -> inv.getArgument(0));
        when(cacheManager.getCache(anyString())).thenReturn(mockCache);

        boolean changed = service.recomputeProductBestPrice(sampleProduct, "AUTO_SYNC", "Đồng bộ đa sàn");

        assertThat(changed).isTrue();
        assertThat(sampleProduct.getPrice()).isEqualTo(29_490_000L);
        assertThat(sampleProduct.getProductUrl()).isEqualTo("https://fptshop.com.vn/dien-thoai/iphone-16-pro-max");
        assertThat(sampleProduct.getIsActive()).isTrue();
        verify(priceHistoryService).recordDailySnapshot(eq(sampleProduct), eq("AUTO_SYNC"), eq("Đồng bộ đa sàn"));
        verify(mockCache, atLeastOnce()).clear();
    }

    @Test
    @DisplayName("Ngừng kinh doanh 1 phần vs toàn bộ: giữ sản phẩm active nếu còn ít nhất 1 nơi bán")
    void shouldKeepProductActiveWhileAtLeastOneOfferRemainsActive() {
        ProductOffer deactivatedTgdd = ProductOffer.builder()
                .id(1L).product(sampleProduct).retailerCode("TGDD").retailerName("Thế Giới Di Động")
                .productUrl("https://www.thegioididong.com/dtdd/iphone-16-pro-max")
                .price(30_990_000L).inStock(false).isActive(false).build();
        ProductOffer activeCps = ProductOffer.builder()
                .id(2L).product(sampleProduct).retailerCode("CELLPHONES").retailerName("CellphoneS")
                .productUrl("https://cellphones.com.vn/iphone-16-pro-max.html")
                .price(29_990_000L).inStock(true).isActive(true).build();

        when(productOfferRepository.findByProductIdOrderByIsActiveDescInStockDescPriceAsc(100L))
                .thenReturn(List.of(activeCps, deactivatedTgdd));
        when(productRepository.save(any(Product.class))).thenAnswer(inv -> inv.getArgument(0));

        service.recomputeProductBestPrice(sampleProduct, "AUTO_SYNC", "Cập nhật");
        assertThat(sampleProduct.getIsActive()).isTrue();
        assertThat(sampleProduct.getPrice()).isEqualTo(29_990_000L);

        // Now all offers are inactive
        activeCps.setIsActive(false);
        when(productOfferRepository.findByProductIdOrderByIsActiveDescInStockDescPriceAsc(100L))
                .thenReturn(List.of(activeCps, deactivatedTgdd));

        service.recomputeProductBestPrice(sampleProduct, "AUTO_SYNC", "Tất cả ngừng bán");
        assertThat(sampleProduct.getIsActive()).isFalse();
    }

    @Test
    @DisplayName("createOffer & deleteOffer: nhận diện nơi bán, chặn trùng URL sang SP khác, tính lại giá")
    void shouldCreateAndDeleteOfferSafely() {
        Product otherProduct = Product.builder().id(200L).build();
        ProductOffer conflictOffer = ProductOffer.builder().id(9L).product(otherProduct).build();
        when(productRepository.findById(100L)).thenReturn(Optional.of(sampleProduct));
        when(productOfferRepository.findByProductUrl("https://fptshop.com.vn/dien-thoai/used"))
                .thenReturn(Optional.of(conflictOffer));

        ProductOfferRequest conflictReq = ProductOfferRequest.builder()
                .productUrl("https://fptshop.com.vn/dien-thoai/used")
                .price(20_000_000L)
                .build();
        assertThatThrownBy(() -> service.createOffer(100L, conflictReq))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("#200");

        String newUrl = "https://cellphones.com.vn/iphone-16-pro-max.html";
        when(productOfferRepository.findByProductUrl(newUrl)).thenReturn(Optional.empty());
        when(productOfferRepository.save(any(ProductOffer.class))).thenAnswer(inv -> {
            ProductOffer o = inv.getArgument(0);
            o.setId(55L);
            return o;
        });
        when(productOfferRepository.findByProductIdOrderByIsActiveDescInStockDescPriceAsc(100L))
                .thenAnswer(inv -> List.of(
                        ProductOffer.builder().id(55L).product(sampleProduct)
                                .retailerCode("CELLPHONES").retailerName("CellphoneS")
                                .productUrl(newUrl).price(28_990_000L).inStock(true).isActive(true).build()
                ));
        when(productRepository.save(any(Product.class))).thenAnswer(inv -> inv.getArgument(0));

        ProductOfferDTO created = service.createOffer(100L, ProductOfferRequest.builder()
                .productUrl(newUrl)
                .price(28_990_000L)
                .originalPrice(34_990_000L)
                .inStock(true)
                .isActive(true)
                .build());

        assertThat(created.getRetailerCode()).isEqualTo("CELLPHONES");
        assertThat(created.getRetailerName()).isEqualTo("CellphoneS");
        assertThat(created.getBestPrice()).isTrue();
        assertThat(sampleProduct.getPrice()).isEqualTo(28_990_000L);

        ProductOffer savedOffer = ProductOffer.builder().id(55L).product(sampleProduct).retailerName("CellphoneS").build();
        when(productOfferRepository.findById(55L)).thenReturn(Optional.of(savedOffer));
        service.deleteOffer(100L, 55L);
        verify(productOfferRepository).delete(savedOffer);
    }
}
