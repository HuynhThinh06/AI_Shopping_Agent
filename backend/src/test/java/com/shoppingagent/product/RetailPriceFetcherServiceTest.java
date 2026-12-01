package com.shoppingagent.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppingagent.product.dto.AutoPriceSyncStatusDTO;
import com.shoppingagent.product.dto.BatchPriceSyncRequest;
import com.shoppingagent.product.dto.BatchPriceSyncResultDTO;
import com.shoppingagent.product.dto.PriceSyncTargetDTO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("RetailPriceFetcherService & DailyPriceAutoSyncService — Tự động lấy & đồng bộ giá")
class RetailPriceFetcherServiceTest {

    @Mock
    private PriceHistoryService priceHistoryService;

    @Mock
    private RetailPriceFetcherService mockFetcher;

    @Test
    @DisplayName("SSRF Whitelist: chỉ cho phép domain bán lẻ được phê duyệt")
    void shouldAllowOnlyWhitelistedRetailDomains() {
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://www.thegioididong.com/dtdd/iphone-15")).isTrue();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://thegioididong.com/laptop/abc")).isTrue();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://www.dienmayxanh.com/laptop/abc")).isTrue();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://www.topzone.vn/iphone/iphone-15")).isTrue();

        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("http://127.0.0.1:8080/api/admin/stats")).isFalse();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("http://169.254.169.254/latest/meta-data")).isFalse();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://evil.thegioididong.com.attacker.com/x")).isFalse();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("file:///etc/passwd")).isFalse();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("   ")).isFalse();
    }

    @Test
    @DisplayName("Parser HTML: trích xuất giá hiện tại từ TGDD ProductGroup JSON-LD & giá gốc từ <del>")
    void shouldExtractFromProductGroupJsonLdAndReactDelTag() {
        String html = """
                <html><head>
                <script type="application/ld+json">
                {
                  "@context": "https://schema.org",
                  "@type": "ProductGroup",
                  "hasVariant": [
                    {
                      "@type": "Product",
                      "sku": "0131491003785",
                      "offers": {
                        "@type": "Offer",
                        "price": 20990000,
                        "availability": "https://schema.org/InStock",
                        "url": "https://www.thegioididong.com/dtdd/iphone-15?code=0131491003785"
                      }
                    },
                    {
                      "@type": "Product",
                      "sku": "0131491009999",
                      "offers": {
                        "@type": "Offer",
                        "price": 22990000,
                        "availability": "https://schema.org/InStock",
                        "url": "https://www.thegioididong.com/dtdd/iphone-15?code=0131491009999"
                      }
                    }
                  ]
                }
                </script>
                </head><body>
                <span class="text-24 font-700 text-red-5">20.990.000<!-- -->đ</span>
                <del class="text-14 text-gray-5">21.990.000<!-- -->đ</del>
                </body></html>
                """;

        RetailPriceFetcherService fetcher = new RetailPriceFetcherService(new ObjectMapper(), 15);
        var defaultRes = fetcher.extractPriceFromHtml(html, "https://www.thegioididong.com/dtdd/iphone-15");
        assertThat(defaultRes).isPresent();
        assertThat(defaultRes.get().price()).isEqualTo(20_990_000L);
        assertThat(defaultRes.get().originalPrice()).isEqualTo(21_990_000L);
        assertThat(defaultRes.get().note()).contains("Thế Giới Di Động");

        // Variant matching by ?code=
        var variantRes = fetcher.extractPriceFromHtml(html, "https://www.thegioididong.com/dtdd/iphone-15?code=0131491009999");
        assertThat(variantRes).isPresent();
        assertThat(variantRes.get().price()).isEqualTo(22_990_000L);
    }

    @Test
    @DisplayName("Parser HTML fallback: hỗ trợ cấu trúc cũ .box-price-present và .box-price-old")
    void shouldExtractLegacyTgddSelectors() {
        String html = """
                <div class="box-price">
                  <p class="box-price-present">16.490.000₫</p>
                  <p class="box-price-old">18.990.000₫</p>
                </div>
                """;

        RetailPriceFetcherService fetcher = new RetailPriceFetcherService(new ObjectMapper(), 15);
        var res = fetcher.extractPriceFromHtml(html, "https://www.thegioididong.com/laptop/asus-vivobook");
        assertThat(res).isPresent();
        assertThat(res.get().price()).isEqualTo(16_490_000L);
        assertThat(res.get().originalPrice()).isEqualTo(18_990_000L);
    }

    @Test
    @DisplayName("DailyPriceAutoSyncService: quét danh sách nguồn, bỏ qua URL lỗi và gọi batchSyncPrices")
    void shouldOrchestrateAutoSyncSafely() {
        List<PriceSyncTargetDTO> targets = List.of(
                PriceSyncTargetDTO.builder()
                        .id(1L)
                        .name("Laptop 1")
                        .price(18_000_000L)
                        .productUrl("https://www.thegioididong.com/laptop/laptop-1")
                        .build(),
                PriceSyncTargetDTO.builder()
                        .id(2L)
                        .name("Evil URL")
                        .price(10_000_000L)
                        .productUrl("https://attacker.example.com/fake")
                        .build(),
                PriceSyncTargetDTO.builder()
                        .id(3L)
                        .name("Fetch Failed")
                        .price(15_000_000L)
                        .productUrl("https://www.thegioididong.com/dtdd/missing")
                        .build()
        );

        when(priceHistoryService.getPriceSyncTargets()).thenReturn(targets);
        when(mockFetcher.fetchPriceDetailed("https://www.thegioididong.com/laptop/laptop-1"))
                .thenReturn(new RetailPriceFetcherService.FetchAttempt(
                        new RetailPriceFetcherService.FetchedRetailPrice(17_490_000L, 19_990_000L, "Đồng bộ tự động"),
                        null,
                        false));
        when(mockFetcher.fetchPriceDetailed("https://www.thegioididong.com/dtdd/missing"))
                .thenReturn(new RetailPriceFetcherService.FetchAttempt(null, "HTTP 404", false));
        when(priceHistoryService.batchSyncPrices(any(BatchPriceSyncRequest.class)))
                .thenReturn(BatchPriceSyncResultDTO.builder()
                        .totalReceived(1)
                        .updatedCount(1)
                        .unchangedCount(0)
                        .skippedAnomalyCount(0)
                        .build());

        DailyPriceAutoSyncService syncService = new DailyPriceAutoSyncService(
                priceHistoryService, mockFetcher, true, "0 0 6 * * *", 0L, 200
        );

        AutoPriceSyncStatusDTO status = syncService.executeSync("SCHEDULED", 200);

        assertThat(status.isEnabled()).isTrue();
        assertThat(status.isRunning()).isFalse();
        assertThat(status.getTotalTargets()).isEqualTo(3);
        assertThat(status.getProcessedCount()).isEqualTo(3);
        assertThat(status.getScrapedCount()).isEqualTo(1);
        assertThat(status.getUpdatedCount()).isEqualTo(1);
        assertThat(status.getFailedCount()).isEqualTo(2);
        assertThat(status.getRecentWarnings()).anyMatch(w -> w.contains("SP #3") && w.contains("HTTP 404"));

        ArgumentCaptor<BatchPriceSyncRequest> batchCaptor = ArgumentCaptor.forClass(BatchPriceSyncRequest.class);
        verify(priceHistoryService).batchSyncPrices(batchCaptor.capture());
        assertThat(batchCaptor.getValue().getSource()).isEqualTo("AUTO_SYNC");
        assertThat(batchCaptor.getValue().getItems()).hasSize(1);
        assertThat(batchCaptor.getValue().getItems().get(0).getProductId()).isEqualTo(1L);
        assertThat(batchCaptor.getValue().getItems().get(0).getPrice()).isEqualTo(17_490_000L);
    }

    @Test
    @DisplayName("DailyPriceAutoSyncService: kích hoạt circuit breaker khi gặp nhiều lỗi kết nối liên tiếp")
    void shouldTripCircuitBreakerOnConsecutiveNetworkFailures() {
        List<PriceSyncTargetDTO> targets = new ArrayList<>();
        for (long i = 1; i <= 15; i++) {
            targets.add(PriceSyncTargetDTO.builder()
                    .id(i)
                    .name("Laptop " + i)
                    .price(15_000_000L)
                    .productUrl("https://www.thegioididong.com/laptop/laptop-" + i)
                    .build());
        }

        when(priceHistoryService.getPriceSyncTargets()).thenReturn(targets);
        when(mockFetcher.fetchPriceDetailed(any()))
                .thenReturn(new RetailPriceFetcherService.FetchAttempt(
                        null, "Hết thời gian chờ kết nối (10s)", true));

        DailyPriceAutoSyncService syncService = new DailyPriceAutoSyncService(
                priceHistoryService, mockFetcher, true, "0 0 6 * * *", 0L, 200, 10
        );

        AutoPriceSyncStatusDTO status = syncService.executeSync("MANUAL", 200);

        assertThat(status.isRunning()).isFalse();
        assertThat(status.getTotalTargets()).isEqualTo(15);
        assertThat(status.getProcessedCount()).isEqualTo(10);
        assertThat(status.getScrapedCount()).isZero();
        assertThat(status.getFailedCount()).isEqualTo(10);
        assertThat(status.getLastMessage()).contains("Dừng sớm");
        assertThat(status.getRecentWarnings()).isNotEmpty();
        assertThat(status.getRecentWarnings()).anyMatch(w -> w.contains("PRICE_SYNC_PROXY_URL"));
        verify(priceHistoryService, never()).batchSyncPrices(any());
    }

    @Test
    @DisplayName("DailyPriceAutoSyncService: fallback đọc trạng thái đồng bộ gần nhất từ CSDL khi RAM vừa khởi động")
    void shouldFallbackToPersistedDbStatusWhenServerMemoryIsFresh() {
        LocalDate latestDate = LocalDate.of(2026, 11, 30);
        LocalDateTime latestTime = LocalDateTime.of(2026, 11, 30, 6, 5, 12);
        when(priceHistoryService.getLastPersistedAutoSyncSummary())
                .thenReturn(Optional.of(new PriceHistoryService.PersistedAutoSyncSummary(
                        latestDate, 171, 171, latestTime)));

        DailyPriceAutoSyncService syncService = new DailyPriceAutoSyncService(
                priceHistoryService, mockFetcher, true, "0 0 6 * * *", 0L, 200, 10
        );

        AutoPriceSyncStatusDTO status = syncService.getStatus();

        assertThat(status.isRunning()).isFalse();
        assertThat(status.getTriggerType()).isEqualTo("DB_SYNCED");
        assertThat(status.getTotalTargets()).isEqualTo(171);
        assertThat(status.getScrapedCount()).isEqualTo(171);
        assertThat(status.getLastFinishedAt()).isEqualTo(latestTime);
        assertThat(status.getLastMessage()).contains("CSDL Neon").contains("171/171");
    }

    @Test
    @DisplayName("isDiscontinuedHtml: nhận diện chính xác nhãn NGƯNG KINH DOANH và JSON-LD Discontinued")
    void shouldDetectDiscontinuedRetailHtmlSafely() {
        assertThat(RetailPriceFetcherService.isDiscontinuedHtml(
                "<div class=\"text-red-5 font-700 text-18\">NGƯNG KINH DOANH</div>")).isTrue();
        assertThat(RetailPriceFetcherService.isDiscontinuedHtml(
                "<script type=\"application/ld+json\">{\"offers\":{\"availability\":\"https://schema.org/Discontinued\"}}</script>")).isTrue();
        assertThat(RetailPriceFetcherService.isDiscontinuedHtml(
                "<script type=\"application/ld+json\">{\"hasVariant\":[{\"offers\":{\"availability\":\"https://schema.org/Discontinued\"}},{\"offers\":{\"availability\":\"https://schema.org/InStock\"}}]}</script>")).isFalse();
        assertThat(RetailPriceFetcherService.isDiscontinuedHtml(
                "<span class=\"text-red-5\">20.990.000đ</span>")).isFalse();
    }

    @Test
    @DisplayName("DailyPriceAutoSyncService: tự động ẩn sản phẩm ngừng kinh doanh và tôn trọng ngưỡng an toàn 30%")
    void shouldAutoDeactivateDiscontinuedWithinSafetyGuard() {
        List<PriceSyncTargetDTO> targets = new ArrayList<>();
        for (long i = 1; i <= 5; i++) {
            targets.add(PriceSyncTargetDTO.builder()
                    .id(i)
                    .name("Phone " + i)
                    .price(10_000_000L)
                    .productUrl("https://www.thegioididong.com/dtdd/phone-" + i)
                    .build());
        }

        when(priceHistoryService.getPriceSyncTargets()).thenReturn(targets);
        for (long i = 1; i <= 4; i++) {
            when(mockFetcher.fetchPriceDetailed("https://www.thegioididong.com/dtdd/phone-" + i))
                    .thenReturn(new RetailPriceFetcherService.FetchAttempt(
                            new RetailPriceFetcherService.FetchedRetailPrice(9_900_000L, 10_990_000L, "Đồng bộ"),
                            null, false, false));
        }
        when(mockFetcher.fetchPriceDetailed("https://www.thegioididong.com/dtdd/phone-5"))
                .thenReturn(new RetailPriceFetcherService.FetchAttempt(
                        null, "Ngừng kinh doanh trên trang nguồn", false, true));
        when(priceHistoryService.batchSyncPrices(any())).thenReturn(BatchPriceSyncResultDTO.builder()
                .totalReceived(4).updatedCount(4).build());
        when(priceHistoryService.deactivateDiscontinuedProducts(Map.of(5L, "Ngừng kinh doanh trên trang nguồn")))
                .thenReturn(1);

        DailyPriceAutoSyncService syncService = new DailyPriceAutoSyncService(
                priceHistoryService, mockFetcher, true, "0 0 6 * * *", 0L, 200, 10);

        AutoPriceSyncStatusDTO status = syncService.executeSync("MANUAL", 200);
        assertThat(status.getLastMessage()).contains("1 tự động ẩn (ngừng bán)");
        verify(priceHistoryService).deactivateDiscontinuedProducts(Map.of(5L, "Ngừng kinh doanh trên trang nguồn"));
    }

    @Test
    @DisplayName("DailyPriceAutoSyncService: chặn tự động ẩn hàng loạt khi tỷ lệ ngừng kinh doanh vượt 30%")
    void shouldSkipBulkDeactivateWhenRatioExceedsThirtyPercent() {
        List<PriceSyncTargetDTO> targets = new ArrayList<>();
        for (long i = 1; i <= 5; i++) {
            targets.add(PriceSyncTargetDTO.builder()
                    .id(i)
                    .name("Phone " + i)
                    .price(10_000_000L)
                    .productUrl("https://www.thegioididong.com/dtdd/phone-" + i)
                    .build());
        }
        when(priceHistoryService.getPriceSyncTargets()).thenReturn(targets);
        when(mockFetcher.fetchPriceDetailed("https://www.thegioididong.com/dtdd/phone-1"))
                .thenReturn(new RetailPriceFetcherService.FetchAttempt(
                        new RetailPriceFetcherService.FetchedRetailPrice(9_900_000L, null, "Đồng bộ"),
                        null, false, false));
        for (long i = 2; i <= 5; i++) {
            when(mockFetcher.fetchPriceDetailed("https://www.thegioididong.com/dtdd/phone-" + i))
                    .thenReturn(new RetailPriceFetcherService.FetchAttempt(
                            null, "Ngừng kinh doanh trên trang nguồn", false, true));
        }
        when(priceHistoryService.batchSyncPrices(any())).thenReturn(BatchPriceSyncResultDTO.builder()
                .totalReceived(1).updatedCount(1).build());

        DailyPriceAutoSyncService syncService = new DailyPriceAutoSyncService(
                priceHistoryService, mockFetcher, true, "0 0 6 * * *", 0L, 200, 10);

        AutoPriceSyncStatusDTO status = syncService.executeSync("MANUAL", 200);
        verify(priceHistoryService, never()).deactivateDiscontinuedProducts(any());
        assertThat(status.getRecentWarnings()).anyMatch(w -> w.contains("ngưỡng an toàn 30%"));
    }

    @Test
    @DisplayName("Đa nơi bán: Whitelist & nhận diện CellphoneS / FPT Shop + phân tích OutOfStock")
    void shouldSupportCellphoneSAndFptShopRetailers() {
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://cellphones.com.vn/iphone-16-pro-max.html")).isTrue();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://fptshop.com.vn/dien-thoai/iphone-16-pro-max")).isTrue();
        assertThat(RetailPriceFetcherService.isAllowedRetailUrl("https://evil-cellphones.com.vn/fake")).isFalse();

        assertThat(RetailPriceFetcherService.detectRetailer("https://www.thegioididong.com/dtdd/abc").code()).isEqualTo("TGDD");
        assertThat(RetailPriceFetcherService.detectRetailer("https://www.dienmayxanh.com/laptop/abc").code()).isEqualTo("DMX");
        assertThat(RetailPriceFetcherService.detectRetailer("https://www.topzone.vn/iphone/abc").code()).isEqualTo("TOPZONE");
        assertThat(RetailPriceFetcherService.detectRetailer("https://cellphones.com.vn/iphone-16.html").code()).isEqualTo("CELLPHONES");
        assertThat(RetailPriceFetcherService.detectRetailer("https://fptshop.com.vn/dien-thoai/iphone-16").code()).isEqualTo("FPTSHOP");
        assertThat(RetailPriceFetcherService.detectRetailer("https://unknown.example.com/p").code()).isEqualTo("OTHER");

        String cpsOutOfStockHtml = """
                <html><head>
                <script type="application/ld+json">
                {
                  "@context": "https://schema.org",
                  "@type": "Product",
                  "name": "Điện thoại iPhone 16 Pro Max 256GB",
                  "offers": {
                    "@type": "Offer",
                    "price": "29990000",
                    "availability": "https://schema.org/OutOfStock"
                  }
                }
                </script>
                </head><body>
                <p class="product__price--through">34.990.000₫</p>
                </body></html>
                """;
        RetailPriceFetcherService fetcher = new RetailPriceFetcherService(new ObjectMapper(), 15);
        var cpsRes = fetcher.extractPriceFromHtml(cpsOutOfStockHtml, "https://cellphones.com.vn/iphone-16-pro-max.html");
        assertThat(cpsRes).isPresent();
        assertThat(cpsRes.get().price()).isEqualTo(29_990_000L);
        assertThat(cpsRes.get().originalPrice()).isEqualTo(34_990_000L);
        assertThat(cpsRes.get().inStock()).isFalse();

        String fptInStockHtml = """
                <html><head>
                <script type="application/ld+json">
                {
                  "@context": "https://schema.org/",
                  "@type": "Product",
                  "name": "Acer Aspire Lite 14",
                  "offers": {
                    "@type": "Offer",
                    "price": 18090000,
                    "availability": "https://schema.org/InStock"
                  }
                }
                </script>
                </head><body>
                <script>self.__next_f.push([1,"\\"originalPrice\\":19990000"])</script>
                </body></html>
                """;
        var fptRes = fetcher.extractPriceFromHtml(fptInStockHtml, "https://fptshop.com.vn/may-tinh-xach-tay/acer-aspire-lite-14");
        assertThat(fptRes).isPresent();
        assertThat(fptRes.get().price()).isEqualTo(18_090_000L);
        assertThat(fptRes.get().originalPrice()).isEqualTo(19_990_000L);
        assertThat(fptRes.get().inStock()).isTrue();
    }

    @Test
    @DisplayName("FPT Shop RSC Variants: khớp đúng dung lượng từ URL gốc và không lấy nhầm giá gốc của bản cao hơn")
    void shouldSelectMatchingFptVariantFromBareUrlWithoutLeakingDefaultOriginalPrice() throws Exception {
        String rscJson = """
                0:["variants":[{"displayName":"Dung lượng","propertyName":"rom","values":[{"value":"256","displayValue":"256 GB","items":[{"code":"00925468","name":"Samsung Galaxy S26 5G 12GB 256GB Xanh SM-S942","displayName":"Samsung Galaxy S26 5G 12GB 256GB","price":22990000,"inventory":4,"isDefaultSku":false}]},{"value":"512","displayValue":"512 GB","items":[{"code":"00925473","name":"Samsung Galaxy S26 5G 12GB 512GB Đen SM-S942","displayName":"Samsung Galaxy S26 5G 12GB 512GB","price":25990000,"inventory":6,"isDefaultSku":true}]}]}]]""";
        ObjectMapper mapper = new ObjectMapper();
        String escapedChunk = mapper.writeValueAsString(rscJson);
        String html = """
                <html><head>
                <script type="application/ld+json">
                {"@type":"Product","name":"Samsung Galaxy S26 5G 12GB","sku":"00925473","offers":{"@type":"Offer","price":25990000,"availability":"https://schema.org/InStock"}}
                </script>
                </head><body>
                <del class="line-through">35.990.000đ</del>
                <script>self.__next_f.push([1,%s])</script>
                </body></html>
                """.formatted(escapedChunk);

        RetailPriceFetcherService fetcher = new RetailPriceFetcherService(mapper, 15);
        var res = fetcher.extractPriceFromHtml(
                html,
                "https://fptshop.com.vn/dien-thoai/samsung-galaxy-s26",
                "Điện thoại Samsung Galaxy S26 5G 12GB/256GB"
        );
        assertThat(res).isPresent();
        assertThat(res.get().price()).isEqualTo(22_990_000L);
        assertThat(res.get().originalPrice()).isNull();
        assertThat(res.get().inStock()).isTrue();
    }

    @Test
    @DisplayName("FPT Shop ?sku=: lấy đủ giá khuyến mãi và giá gốc khi URL đã ghim đúng SKU")
    void shouldExtractBothSaleAndOriginalPriceWhenFptSkuUrlMatchesRenderedVariant() throws Exception {
        String rscJson = """
                0:["variants":[{"displayName":"Dung lượng","propertyName":"rom","values":[{"value":"256","displayValue":"256 GB","items":[{"code":"00925468","name":"Samsung Galaxy S26 5G 12GB 256GB Xanh SM-S942","displayName":"Samsung Galaxy S26 5G 12GB 256GB","price":22990000,"inventory":4,"isDefaultSku":false}]},{"value":"512","displayValue":"512 GB","items":[{"code":"00925473","name":"Samsung Galaxy S26 5G 12GB 512GB Đen SM-S942","displayName":"Samsung Galaxy S26 5G 12GB 512GB","price":25990000,"inventory":6,"isDefaultSku":true}]}]}]]""";
        ObjectMapper mapper = new ObjectMapper();
        String escapedChunk = mapper.writeValueAsString(rscJson);
        String html = """
                <html><head>
                <script type="application/ld+json">
                {"@type":"Product","name":"Samsung Galaxy S26 5G 12GB","sku":"00925468","offers":{"@type":"Offer","price":22990000,"availability":"https://schema.org/InStock"}}
                </script>
                </head><body>
                <span class="line-through">29.990.000đ</span>
                <script>self.__next_f.push([1,%s])</script>
                </body></html>
                """.formatted(escapedChunk);

        RetailPriceFetcherService fetcher = new RetailPriceFetcherService(mapper, 15);
        var res = fetcher.extractPriceFromHtml(
                html,
                "https://fptshop.com.vn/dien-thoai/samsung-galaxy-s26?sku=00925468",
                "Điện thoại Samsung Galaxy S26 5G 12GB/256GB"
        );
        assertThat(res).isPresent();
        assertThat(res.get().price()).isEqualTo(22_990_000L);
        assertThat(res.get().originalPrice()).isEqualTo(29_990_000L);
        assertThat(res.get().inStock()).isTrue();
    }

    @Test
    @DisplayName("FPT Shop Variant Mismatch Guard: trả về rỗng khi trang nguồn không có đúng dung lượng")
    void shouldReturnEmptyWhenFptPageLacksExpectedStorageVariant() throws Exception {
        String rscJson = """
                0:["variants":[{"displayName":"Dung lượng","propertyName":"rom","values":[{"value":"128","displayValue":"128 GB","items":[{"code":"00927439","name":"Xiaomi Redmi A7 Pro 4GB 128GB Đen","displayName":"Xiaomi Redmi A7 Pro 4GB 128GB (NFC)","price":5090000,"inventory":12,"isDefaultSku":true}]}]}]]""";
        ObjectMapper mapper = new ObjectMapper();
        String escapedChunk = mapper.writeValueAsString(rscJson);
        String html = """
                <html><head>
                <script type="application/ld+json">
                {"@type":"Product","name":"Xiaomi Redmi A7 Pro 4GB","sku":"00927439","offers":{"@type":"Offer","price":5090000,"availability":"https://schema.org/InStock"}}
                </script>
                </head><body>
                <script>self.__next_f.push([1,%s])</script>
                </body></html>
                """.formatted(escapedChunk);

        RetailPriceFetcherService fetcher = new RetailPriceFetcherService(mapper, 15);
        var res = fetcher.extractPriceFromHtml(
                html,
                "https://fptshop.com.vn/dien-thoai/xiaomi-redmi-a7-pro",
                "Điện thoại Xiaomi Redmi A7 Pro 4GB/64GB"
        );
        assertThat(res).isEmpty();
    }

    @Test
    @DisplayName("FPT Shop Out-of-Stock SKU Fallback: fallback sang màu cùng dung lượng còn hàng hoặc đánh dấu hết hàng")
    void shouldHandleOutOfStockFptSkuGracefully() throws Exception {
        String rscJson = """
                0:["variants":[{"displayName":"Dung lượng","propertyName":"rom","values":[{"value":"128","displayValue":"128 GB","items":[{"code":"00904306","name":"iPhone 15 Pro 128GB Titan Tự nhiên","displayName":"iPhone 15 Pro 128GB","price":25990000,"inventory":0,"isDefaultSku":false}]},{"value":"256","displayValue":"256 GB","items":[{"code":"00904307","name":"iPhone 15 Pro 256GB Đen","displayName":"iPhone 15 Pro 256GB","price":28990000,"inventory":0,"isDefaultSku":false},{"code":"00904308","name":"iPhone 15 Pro 256GB Xanh","displayName":"iPhone 15 Pro 256GB","price":22990000,"inventory":3,"isDefaultSku":false}]}]}]]""";
        ObjectMapper mapper = new ObjectMapper();
        String escapedChunk = mapper.writeValueAsString(rscJson);
        String html = """
                <html><head>
                <script type="application/ld+json">
                {"@type":"Product","name":"iPhone 15 Pro","sku":"00904307","offers":{"@type":"Offer","price":0,"availability":"https://schema.org/InStock"}}
                </script>
                </head><body>
                <script>self.__next_f.push([1,%s])</script>
                </body></html>
                """.formatted(escapedChunk);

        RetailPriceFetcherService fetcher = new RetailPriceFetcherService(mapper, 15);

        // Sibling color of same 256GB is in stock -> picks 22.990.000 & inStock=true
        var siblingInStock = fetcher.extractPriceFromHtml(
                html,
                "https://fptshop.com.vn/dien-thoai/iphone-15-pro-256gb?sku=00904307",
                "iPhone 15 Pro 256GB"
        );
        assertThat(siblingInStock).isPresent();
        assertThat(siblingInStock.get().price()).isEqualTo(22_990_000L);
        assertThat(siblingInStock.get().inStock()).isTrue();

        // All colors of 128GB are inventory=0 -> picks 25.990.000 & inStock=false
        var allOut = fetcher.extractPriceFromHtml(
                html,
                "https://fptshop.com.vn/dien-thoai/iphone-15-pro-128gb?sku=00904306",
                "iPhone 15 Pro 128GB"
        );
        assertThat(allOut).isPresent();
        assertThat(allOut.get().price()).isEqualTo(25_990_000L);
        assertThat(allOut.get().inStock()).isFalse();
    }

    @Test
    @DisplayName("buildVariantHint & RAM/ROM helper: ghép đúng specs và không nhầm 64GB thành RAM")
    void shouldBuildVariantHintAndDisambiguateRamFromStorage() {
        String hint = RetailPriceFetcherService.buildVariantHint(
                "iPhone 15 Pro",
                Map.of("ram", 8, "storage", 1024)
        );
        assertThat(hint).contains("iPhone 15 Pro").contains("8GB").contains("1TB");

        assertThat(RetailPriceFetcherService.extractStorageGb("Xiaomi Redmi A7 Pro 64GB")).isEqualTo(64);
        assertThat(RetailPriceFetcherService.extractRamGb("Xiaomi Redmi A7 Pro 64GB", 64)).isNull();
        assertThat(RetailPriceFetcherService.extractRamGb("Samsung Galaxy S26 5G 12GB/256GB", 256)).isEqualTo(12);
    }
}
