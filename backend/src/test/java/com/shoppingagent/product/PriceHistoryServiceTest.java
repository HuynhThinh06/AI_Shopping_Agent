package com.shoppingagent.product;

import com.shoppingagent.audit.AuditAction;
import com.shoppingagent.audit.AuditLogService;
import com.shoppingagent.product.dto.BatchPriceSyncRequest;
import com.shoppingagent.product.dto.BatchPriceSyncResultDTO;
import com.shoppingagent.product.dto.PriceSyncItemRequest;
import com.shoppingagent.product.dto.ProductPriceHistoryDTO;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.ProductPriceHistory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("PriceHistoryService — Kiểm thử cập nhật giá theo ngày & lịch sử biến động giá")
class PriceHistoryServiceTest {

    @Mock
    private ProductRepository productRepository;

    @Mock
    private ProductPriceHistoryRepository priceHistoryRepository;

    @Mock
    private CacheManager cacheManager;

    @Mock
    private Cache cache;

    @Mock
    private AuditLogService auditLogService;

    private PriceHistoryService priceHistoryService;

    @BeforeEach
    void setUp() {
        priceHistoryService = new PriceHistoryService(
                productRepository,
                priceHistoryRepository,
                cacheManager,
                auditLogService
        );
    }

    @Test
    @DisplayName("Chuẩn hóa originalPrice: trả về null nếu <= price hoặc <= 0")
    void shouldNormalizeOriginalPriceSafely() {
        assertThat(PriceHistoryService.normalizeOriginalPrice(15_000_000L, 14_000_000L)).isNull();
        assertThat(PriceHistoryService.normalizeOriginalPrice(15_000_000L, 15_000_000L)).isNull();
        assertThat(PriceHistoryService.normalizeOriginalPrice(15_000_000L, 0L)).isNull();
        assertThat(PriceHistoryService.normalizeOriginalPrice(15_000_000L, 20_000_000L)).isEqualTo(20_000_000L);
        assertThat(PriceHistoryService.computeDiscountPercent(15_000_000L, 20_000_000L)).isEqualTo(25);
        assertThat(PriceHistoryService.computeDiscountPercent(15_000_000L, 15_000_000L)).isNull();
    }

    @Test
    @DisplayName("recordDailySnapshot: upsert idempotent cùng ngày (ghi đè snapshot ngày hôm nay)")
    void shouldUpsertSameDaySnapshotIdempotently() {
        LocalDate today = LocalDate.now(PriceHistoryService.VN_ZONE);
        Product product = Product.builder()
                .id(10L)
                .name("Laptop Test")
                .price(17_990_000L)
                .originalPrice(19_990_000L)
                .build();

        ProductPriceHistory existing = ProductPriceHistory.builder()
                .id(99L)
                .product(product)
                .recordedDate(today)
                .price(18_500_000L)
                .source("INITIAL")
                .recordedAt(LocalDateTime.now(PriceHistoryService.VN_ZONE).minusHours(2))
                .build();

        when(priceHistoryRepository.findByProductIdAndRecordedDate(10L, today))
                .thenReturn(Optional.of(existing));

        priceHistoryService.recordDailySnapshot(product, "admin_manual", "Flash sale");

        ArgumentCaptor<ProductPriceHistory> captor = ArgumentCaptor.forClass(ProductPriceHistory.class);
        verify(priceHistoryRepository).save(captor.capture());

        ProductPriceHistory saved = captor.getValue();
        assertThat(saved.getId()).isEqualTo(99L);
        assertThat(saved.getPrice()).isEqualTo(17_990_000L);
        assertThat(saved.getOriginalPrice()).isEqualTo(19_990_000L);
        assertThat(saved.getSource()).isEqualTo("ADMIN_MANUAL");
        assertThat(saved.getNote()).isEqualTo("Flash sale");
    }

    @Test
    @DisplayName("batchSyncPrices: cập nhật giá thành công, xóa cache và ghi AuditLog")
    void shouldBatchSyncPricesSuccessfully() {
        Product product = Product.builder()
                .id(1L)
                .sku("LAP-01")
                .name("Asus Vivobook")
                .price(16_000_000L)
                .originalPrice(18_000_000L)
                .isActive(true)
                .build();

        when(productRepository.findById(1L)).thenReturn(Optional.of(product));
        when(productRepository.save(any(Product.class))).thenAnswer(inv -> inv.getArgument(0));
        when(priceHistoryRepository.findByProductIdAndRecordedDate(eq(1L), any(LocalDate.class)))
                .thenReturn(Optional.empty());
        when(cacheManager.getCache(anyString())).thenReturn(cache);

        BatchPriceSyncRequest request = BatchPriceSyncRequest.builder()
                .source("AUTO_SYNC")
                .items(List.of(
                        PriceSyncItemRequest.builder()
                                .productId(1L)
                                .price(15_490_000L)
                                .originalPrice(18_490_000L)
                                .note("Giảm thêm cuối tuần")
                                .build()
                ))
                .build();

        BatchPriceSyncResultDTO result = priceHistoryService.batchSyncPrices(request);

        assertThat(result.getTotalReceived()).isEqualTo(1);
        assertThat(result.getUpdatedCount()).isEqualTo(1);
        assertThat(result.getUnchangedCount()).isZero();
        assertThat(result.getSkippedAnomalyCount()).isZero();
        assertThat(product.getPrice()).isEqualTo(15_490_000L);
        assertThat(product.getOriginalPrice()).isEqualTo(18_490_000L);
        assertThat(product.getPriceUpdatedAt()).isNotNull();

        verify(cacheManager, atLeastOnce()).getCache("productDetails");
        verify(cache, atLeastOnce()).clear();
        verify(auditLogService).log(eq(AuditAction.PRODUCT_PRICE_SYNC), eq("PRODUCT"), isNull(), anyString(), anyMap());
    }

    @Test
    @DisplayName("batchSyncPrices: chặn biến động giá bất thường (>70% giảm hoặc >3x tăng) trừ khi allowLargeDrop=true")
    void shouldGuardAgainstAnomalousPriceChanges() {
        Product product = Product.builder()
                .id(2L)
                .name("MacBook Air")
                .price(25_000_000L)
                .isActive(true)
                .build();

        when(productRepository.findById(2L)).thenReturn(Optional.of(product));

        // 1. Giảm > 70% bị chặn khi allowLargeDrop = false
        BatchPriceSyncRequest dropBlocked = BatchPriceSyncRequest.builder()
                .source("AUTO_SYNC")
                .allowLargeDrop(false)
                .items(List.of(
                        PriceSyncItemRequest.builder().productId(2L).price(5_000_000L).build()
                ))
                .build();

        BatchPriceSyncResultDTO blockedRes = priceHistoryService.batchSyncPrices(dropBlocked);
        assertThat(blockedRes.getSkippedAnomalyCount()).isEqualTo(1);
        assertThat(blockedRes.getUpdatedCount()).isZero();
        assertThat(blockedRes.getWarnings()).hasSize(1);
        assertThat(product.getPrice()).isEqualTo(25_000_000L);

        // 2. Tăng > 3 lần cũng bị chặn khi allowLargeDrop = false
        BatchPriceSyncRequest spikeBlocked = BatchPriceSyncRequest.builder()
                .source("AUTO_SYNC")
                .allowLargeDrop(false)
                .items(List.of(
                        PriceSyncItemRequest.builder().productId(2L).price(80_000_000L).build()
                ))
                .build();
        BatchPriceSyncResultDTO spikeRes = priceHistoryService.batchSyncPrices(spikeBlocked);
        assertThat(spikeRes.getSkippedAnomalyCount()).isEqualTo(1);

        // 3. Cho phép khi allowLargeDrop = true
        when(productRepository.save(any(Product.class))).thenAnswer(inv -> inv.getArgument(0));
        when(priceHistoryRepository.findByProductIdAndRecordedDate(eq(2L), any(LocalDate.class)))
                .thenReturn(Optional.empty());
        BatchPriceSyncRequest allowed = BatchPriceSyncRequest.builder()
                .source("ADMIN_MANUAL")
                .allowLargeDrop(true)
                .items(List.of(
                        PriceSyncItemRequest.builder().productId(2L).price(5_000_000L).build()
                ))
                .build();
        BatchPriceSyncResultDTO allowedRes = priceHistoryService.batchSyncPrices(allowed);
        assertThat(allowedRes.getUpdatedCount()).isEqualTo(1);
        assertThat(product.getPrice()).isEqualTo(5_000_000L);
    }

    @Test
    @DisplayName("getPriceHistory: tính đúng min/max/avg/chênh lệch giá và fallback baseline")
    void shouldComputePriceHistoryAnalyticsAndFallback() {
        LocalDate today = LocalDate.now(PriceHistoryService.VN_ZONE);
        Product product = Product.builder()
                .id(5L)
                .name("iPhone 15")
                .price(19_000_000L)
                .originalPrice(22_000_000L)
                .isActive(true)
                .build();

        List<ProductPriceHistory> rows = List.of(
                ProductPriceHistory.builder().product(product).recordedDate(today.minusDays(2)).price(21_000_000L).source("AUTO_SYNC").build(),
                ProductPriceHistory.builder().product(product).recordedDate(today.minusDays(1)).price(20_000_000L).source("AUTO_SYNC").build(),
                ProductPriceHistory.builder().product(product).recordedDate(today).price(19_000_000L).originalPrice(22_000_000L).source("AUTO_SYNC").build()
        );

        when(productRepository.findById(5L)).thenReturn(Optional.of(product));
        when(priceHistoryRepository.findByProductIdAndRecordedDateGreaterThanEqualOrderByRecordedDateAsc(eq(5L), any()))
                .thenReturn(rows);

        ProductPriceHistoryDTO dto = priceHistoryService.getPriceHistory(5L, 30, false);

        assertThat(dto.getLowestPrice()).isEqualTo(19_000_000L);
        assertThat(dto.getHighestPrice()).isEqualTo(21_000_000L);
        assertThat(dto.getAveragePrice()).isEqualTo(20_000_000L);
        assertThat(dto.getPreviousPrice()).isEqualTo(20_000_000L);
        assertThat(dto.getPriceChange()).isEqualTo(-1_000_000L);
        assertThat(dto.getPriceChangePercent()).isEqualTo(-5.0);
        assertThat(dto.getIsLowestInPeriod()).isTrue();
        assertThat(dto.getPoints()).hasSize(3);

        // Fallback baseline khi chưa có lịch sử
        when(priceHistoryRepository.findByProductIdAndRecordedDateGreaterThanEqualOrderByRecordedDateAsc(eq(5L), any()))
                .thenReturn(List.of());
        ProductPriceHistoryDTO fallback = priceHistoryService.getPriceHistory(5L, 30, false);
        assertThat(fallback.getPoints()).hasSize(1);
        assertThat(fallback.getPoints().get(0).getSource()).isEqualTo("CURRENT");
        assertThat(fallback.getPreviousPrice()).isNull();
    }

    @Test
    @DisplayName("getPriceHistory: ẩn sản phẩm ngừng bán đối với người dùng thường")
    void shouldHideInactiveProductHistoryFromNonAdmin() {
        Product inactive = Product.builder()
                .id(7L)
                .name("Hidden Phone")
                .price(10_000_000L)
                .isActive(false)
                .build();
        when(productRepository.findById(7L)).thenReturn(Optional.of(inactive));

        assertThatThrownBy(() -> priceHistoryService.getPriceHistory(7L, 30, false))
                .isInstanceOf(ProductNotFoundException.class);
    }
}
