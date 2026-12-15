package com.shoppingagent.search;

import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.search.dto.ExtractedCriteria;
import com.shoppingagent.search.dto.RankedProduct;
import com.shoppingagent.shared.entity.Product;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
@DisplayName("RankingService — Kiểm thử thuật toán xếp hạng đa tiêu chí (Weighted Scoring)")
class RankingServiceTest {

    @Mock
    private ProductRepository productRepository;

    @InjectMocks
    private RankingService rankingService;

    private static final Map<String, Double> WEIGHTS = Map.of(
            "price", 0.35,
            "spec_match", 0.45,
            "rating", 0.20
    );

    @Test
    @DisplayName("Sản phẩm giá rẻ hơn sẽ có điểm giá cao hơn khi các yếu tố khác ngang nhau")
    void shouldRankCheaperProductHigherWhenSpecsAndRatingAreEqual() {
        Product cheap = buildProduct(1L, "Laptop Rẻ", 15_000_000L, new BigDecimal("4.5"), Map.of("ram", 16));
        Product expensive = buildProduct(2L, "Laptop Đắt", 30_000_000L, new BigDecimal("4.5"), Map.of("ram", 16));

        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setRequiredSpecs(Map.of("ram", "16"));

        List<RankedProduct> results = rankingService.rank(List.of(cheap, expensive), criteria, WEIGHTS, 10);

        assertThat(results).hasSize(2);
        assertThat(results.get(0).getProductId()).isEqualTo(1L);
        assertThat(results.get(0).getScore()).isGreaterThan(results.get(1).getScore());
        assertThat(results.get(0).getRankPosition()).isEqualTo(1);
        assertThat(results.get(1).getRankPosition()).isEqualTo(2);
    }

    @Test
    @DisplayName("Sản phẩm khớp thông số (SpecMatch) 100% khi tất cả spec yêu cầu đều thỏa mãn")
    void shouldCalculateFullSpecMatchWhenAllSpecsSatisfied() {
        Product product = buildProduct(1L, "Laptop Gaming", 25_000_000L, new BigDecimal("4.8"),
                Map.of("ram", 16, "storage", 512, "cpu", "Intel Core i7"));

        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setRequiredSpecs(Map.of(
                "ram", ">=16",
                "storage", ">=512",
                "cpu", "i7"
        ));

        List<RankedProduct> results = rankingService.rank(List.of(product), criteria, WEIGHTS, 10);

        assertThat(results).isNotEmpty();
        assertThat(results.get(0).getSpecMatchScore()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Hỗ trợ so sánh toán tử trong specs: >=, <=, >, < và chuỗi không phân biệt hoa thường")
    void shouldHandleVariousOperatorsInSpecMatch() {
        Product p1 = buildProduct(1L, "P1", 20_000_000L, new BigDecimal("4.0"),
                Map.of("ram", 16, "storage", 256, "chipset", "Snapdragon 8 Gen 2"));

        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setRequiredSpecs(Map.of(
                "ram", "<=32",
                "storage", "<512",
                "chipset", "snapdragon"
        ));

        List<RankedProduct> results = rankingService.rank(List.of(p1), criteria, WEIGHTS, 10);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getSpecMatchScore()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Trả về danh sách rỗng khi không có sản phẩm đầu vào")
    void shouldReturnEmptyListWhenProductsEmpty() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        List<RankedProduct> results = rankingService.rank(Collections.emptyList(), criteria, WEIGHTS, 10);

        assertThat(results).isEmpty();
    }

    @Test
    @DisplayName("Giới hạn đúng top-K sản phẩm trả về")
    void shouldLimitResultsToTopK() {
        List<Product> products = new ArrayList<>();
        for (long i = 1; i <= 15; i++) {
            products.add(buildProduct(i, "Laptop " + i, 10_000_000L + i * 1_000_000L,
                    new BigDecimal("4.0"), Map.of("ram", 8)));
        }

        ExtractedCriteria criteria = new ExtractedCriteria();
        List<RankedProduct> results = rankingService.rank(products, criteria, WEIGHTS, 5);

        assertThat(results).hasSize(5);
        for (int i = 0; i < 5; i++) {
            assertThat(results.get(i).getRankPosition()).isEqualTo(i + 1);
        }
    }

    @Test
    @DisplayName("Áp dụng đúng trọng số Admin từ DB khi criteria.weight* đều bằng null")
    void shouldApplyAdminDatabaseWeightsWhenCriteriaWeightsAreNull() {
        Product cheapLowRating = buildProduct(1L, "Laptop Giá Rẻ", 10_000_000L, new BigDecimal("3.0"), Map.of("ram", 16));
        Product expensiveHighRating = buildProduct(2L, "Laptop Rating Cao", 30_000_000L, new BigDecimal("5.0"), Map.of("ram", 16));

        ExtractedCriteria neutralCriteria = new ExtractedCriteria();
        neutralCriteria.setRequiredSpecs(Map.of("ram", ">=16"));
        // Giả lập câu truy vấn trung tính -> weight* = null -> dùng trọng số từ Admin DB
        neutralCriteria.setWeightPrice(null);
        neutralCriteria.setWeightRating(null);
        neutralCriteria.setWeightSpec(null);

        Map<String, Double> priceHeavyDbWeights = Map.of(
                "price", 0.80,
                "rating", 0.10,
                "spec_match", 0.10
        );
        List<RankedProduct> priceFocused = rankingService.rank(
                List.of(cheapLowRating, expensiveHighRating), neutralCriteria, priceHeavyDbWeights, 5);
        assertThat(priceFocused.get(0).getProductId()).isEqualTo(1L);

        Map<String, Double> ratingHeavyDbWeights = Map.of(
                "price", 0.10,
                "rating", 0.80,
                "spec_match", 0.10
        );
        List<RankedProduct> ratingFocused = rankingService.rank(
                List.of(cheapLowRating, expensiveHighRating), neutralCriteria, ratingHeavyDbWeights, 5);
        assertThat(ratingFocused.get(0).getProductId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("Điện thoại phổ thông (Masstel 430k) không thể đứng trên smartphone cho nhu cầu văn phòng")
    void shouldRankOfficeSmartphonesAboveFeaturePhoneEvenWithEmptyRequiredSpecs() {
        Product masstel = Product.builder()
                .id(323L).name("Điện thoại Masstel IZI 10 4G Type-C").brand("Masstel")
                .price(430_000L).avgRating(new BigDecimal("4.60")).reviewCount(5)
                .specs(Map.of("battery", 1000, "chipset", "Unisoc UMS9117", "screen_size", 1.77, "material", "Khung & Mặt lưng nhựa"))
                .isActive(true).build();

        Product motorola = Product.builder()
                .id(306L).name("Điện thoại Motorola Edge 60 Fusion 5G 8GB/256GB").brand("Motorola")
                .price(6_840_000L).avgRating(new BigDecimal("4.90")).reviewCount(35)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 256, "battery", 5500, "charging", 68,
                        "chipset", "MediaTek Dimensity 7400 8 nhân", "camera", 50, "screen_size", 6.7, "refresh_rate", 120))
                .isActive(true).build();

        Product samsung = Product.builder()
                .id(186L).name("Điện thoại Samsung Galaxy S26 FE 5G 8GB/128GB").brand("Samsung")
                .price(15_840_000L).avgRating(new BigDecimal("4.70")).reviewCount(40)
                .specs(Map.of("os", "One UI 9.0 (Android 17)", "ram", 8, "storage", 128, "battery", 4900, "charging", 45,
                        "chipset", "Exynos 2400e", "camera", 50, "screen_size", 6.7, "refresh_rate", 120, "material", "Khung nhôm & Mặt lưng kính"))
                .isActive(true).build();

        ExtractedCriteria officePhone = new ExtractedCriteria();
        officePhone.setCategoryCode("phone");
        officePhone.setTarget("office");
        officePhone.setRequiredSpecs(Collections.emptyMap());

        Map<String, Double> phoneWeights = Map.of("price", 0.30, "spec_match", 0.40, "rating", 0.30);
        List<RankedProduct> results = rankingService.rank(List.of(masstel, motorola, samsung), officePhone, phoneWeights, 10);

        assertThat(results).hasSize(3);
        assertThat(results.get(0).getProductId()).isEqualTo(306L);
        assertThat(results.get(2).getProductId()).isEqualTo(323L);
        RankedProduct masstelRanked = results.get(2);
        assertThat(masstelRanked.getSpecMatchScore()).isLessThanOrEqualTo(0.15);
    }

    @Test
    @DisplayName("Chuẩn hóa giá log-scale tránh outlier giá siêu rẻ bóp nghẹt phân khúc tầm trung")
    void shouldUseLogScalePriceNormalizationSoMidRangeIsNotCrushed() {
        Product outlierCheap = buildProduct(1L, "Máy siêu rẻ", 430_000L, new BigDecimal("4.0"), Map.of("ram", 4));
        Product midRange = buildProduct(2L, "Smartphone 10 triệu", 10_000_000L, new BigDecimal("4.0"), Map.of("ram", 8));
        Product flagship = buildProduct(3L, "Flagship 50 triệu", 50_000_000L, new BigDecimal("4.0"), Map.of("ram", 16));

        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");

        List<RankedProduct> results = rankingService.rank(List.of(outlierCheap, midRange, flagship), criteria, WEIGHTS, 10);
        RankedProduct midRanked = results.stream().filter(r -> r.getProductId().equals(2L)).findFirst().orElseThrow();

        // Với 1/price cũ, 10M trong [430k, 50M] chỉ đạt ~0.035; log-scale giữ > 0.30
        assertThat(midRanked.getPriceScore()).isGreaterThan(0.30);
    }

    @Test
    @DisplayName("Bayesian Rating Smoothing ưu tiên sản phẩm nhiều review đáng tin cậy hơn mẫu quá ít review")
    void shouldFavorHighReviewConfidenceWithBayesianRatingSmoothing() {
        Product fewReviews = Product.builder()
                .id(1L).name("Phone A").brand("BrandA").price(10_000_000L)
                .avgRating(new BigDecimal("4.80")).reviewCount(2)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 256, "battery", 5000, "screen_size", 6.7))
                .isActive(true).build();

        Product manyReviews = Product.builder()
                .id(2L).name("Phone B").brand("BrandB").price(10_000_000L)
                .avgRating(new BigDecimal("4.75")).reviewCount(80)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 256, "battery", 5000, "screen_size", 6.7))
                .isActive(true).build();

        Product anchorLow = Product.builder()
                .id(3L).name("Phone C").brand("BrandC").price(10_000_000L)
                .avgRating(new BigDecimal("3.80")).reviewCount(40)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 256, "battery", 5000, "screen_size", 6.7))
                .isActive(true).build();

        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        Map<String, Double> ratingWeights = Map.of("price", 0.10, "spec_match", 0.20, "rating", 0.70);

        List<RankedProduct> results = rankingService.rank(List.of(fewReviews, manyReviews, anchorLow), criteria, ratingWeights, 10);

        assertThat(results.get(0).getProductId()).isEqualTo(2L);
        assertThat(results.get(0).getRatingScore()).isGreaterThan(results.get(1).getRatingScore());
    }

    @Test
    @DisplayName("iPhone thiếu trường 'ram' vẫn được nhận diện là smartphone cao cấp, không bị nhầm là máy cục gạch")
    void shouldRecognizeIosSmartphoneWithoutRamKeyAsFullSmartphone() {
        Product iphone17 = Product.builder()
                .id(185L).name("Điện thoại iPhone 17 256GB").brand("iPhone")
                .price(28_990_000L).avgRating(new BigDecimal("4.70")).reviewCount(30)
                .specs(Map.of("os", "iOS 26", "camera", 48, "battery", 5000, "chipset", "Apple A19 6 nhân",
                        "storage", 256, "charging", 40, "screen_size", 6.3, "refresh_rate", 120,
                        "material", "Khung nhôm & Mặt lưng kính cường lực"))
                .isActive(true).build();

        assertThat(DeviceClassificationHelper.isFeaturePhone(iphone17)).isFalse();

        ExtractedCriteria officePhone = new ExtractedCriteria();
        officePhone.setCategoryCode("phone");
        officePhone.setTarget("office");
        officePhone.setRequiredSpecs(Map.of("storage", ">=128", "battery", ">=4000"));

        List<RankedProduct> results = rankingService.rank(List.of(iphone17), officePhone, WEIGHTS, 5);
        assertThat(results).hasSize(1);
        assertThat(results.get(0).getSpecMatchScore()).isEqualTo(1.0);
        assertThat(rankingService.computeHardwareAndPersonaScore(iphone17, officePhone)).isGreaterThan(0.80);
    }

    @Test
    @DisplayName("Phân biệt người lớn tuổi (smartphone màn to) vs người dùng cục gạch ('basic')")
    void shouldRankLargeScreenSmartphoneAboveFeaturePhoneForElderlyWhileBasicFavorsFeaturePhone() {
        Product featurePhone = Product.builder()
                .id(323L).name("Điện thoại Masstel IZI 10 4G Type-C").brand("Masstel")
                .price(430_000L).avgRating(new BigDecimal("4.60")).reviewCount(5)
                .specs(Map.of("battery", 1000, "screen_size", 1.77))
                .isActive(true).build();
        Product bigSmartphone = Product.builder()
                .id(251L).name("Điện thoại realme C85 8GB/128GB").brand("realme")
                .price(6_140_000L).avgRating(new BigDecimal("4.60")).reviewCount(25)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 128, "battery", 7000, "screen_size", 6.8, "refresh_rate", 144))
                .isActive(true).build();

        Map<String, Double> phoneWeights = Map.of("price", 0.30, "spec_match", 0.40, "rating", 0.30);

        ExtractedCriteria elderly = new ExtractedCriteria();
        elderly.setCategoryCode("phone");
        elderly.setTarget("elderly");
        List<RankedProduct> elderlyRanked = rankingService.rank(List.of(featurePhone, bigSmartphone), elderly, phoneWeights, 5);
        assertThat(elderlyRanked.get(0).getProductId()).isEqualTo(251L);

        ExtractedCriteria basic = new ExtractedCriteria();
        basic.setCategoryCode("phone");
        basic.setTarget("basic");
        List<RankedProduct> basicRanked = rankingService.rank(List.of(featurePhone, bigSmartphone), basic, phoneWeights, 5);
        assertThat(basicRanked.get(0).getProductId()).isEqualTo(323L);
    }

    @Test
    @DisplayName("targetBudget=15M: máy sát vùng 15 triệu đạt priceScore vượt trội so với máy quá rẻ 6.8 triệu")
    void shouldScorePricesNearTargetBudgetHighest() {
        Product tooCheap = Product.builder()
                .id(1L).name("Phone 6.8M").brand("BrandA").price(6_840_000L)
                .avgRating(new BigDecimal("4.70")).reviewCount(25)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 128, "battery", 5000, "screen_size", 6.7))
                .isActive(true).build();
        Product onTarget = Product.builder()
                .id(2L).name("Phone 15.8M").brand("Samsung").price(15_840_000L)
                .avgRating(new BigDecimal("4.70")).reviewCount(25)
                .specs(Map.of("os", "Android 16", "ram", 8, "storage", 128, "battery", 4900, "screen_size", 6.7))
                .isActive(true).build();

        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setTarget("office");
        criteria.setTargetBudget(15_000_000L);

        List<RankedProduct> results = rankingService.rank(List.of(tooCheap, onTarget), criteria, WEIGHTS, 5);
        assertThat(results.get(0).getProductId()).isEqualTo(2L);
        assertThat(results.get(0).getPriceScore()).isGreaterThan(0.95);
        assertThat(results.get(1).getPriceScore()).isLessThan(0.05);
    }

    @Test
    @DisplayName("Laptop xem phim giải trí ưu tiên màn OLED/pin lớn thay vì laptop gaming RTX nặng nề")
    void shouldRankOledEntertainmentLaptopAboveHeavyGamingLaptop() {
        Product oledSlim = Product.builder()
                .id(290L).name("Laptop Lenovo Ideapad Slim 5 OLED 14AKP10").brand("Lenovo")
                .price(25_000_000L).avgRating(new BigDecimal("4.80")).reviewCount(20)
                .specs(Map.of("cpu", "AMD Ryzen AI 5 - 330", "ram", 16, "storage", 1024, "weight", 1.39, "battery", 60.0, "screen_size", 15.3, "refresh_rate", 120))
                .isActive(true).build();
        Product heavyRtx = Product.builder()
                .id(200L).name("Laptop Asus TUF Gaming FA506NCQ").brand("Asus")
                .price(25_500_000L).avgRating(new BigDecimal("4.60")).reviewCount(20)
                .specs(Map.of("cpu", "AMD Ryzen 7 - 170", "ram", 16, "storage", 512, "vga", "Card rời - NVIDIA GeForce RTX 3050", "weight", 2.3, "battery", 48.0, "screen_size", 15.6, "refresh_rate", 144))
                .isActive(true).build();

        ExtractedCriteria entertainment = new ExtractedCriteria();
        entertainment.setCategoryCode("laptop");
        entertainment.setTarget("entertainment");

        List<RankedProduct> ranked = rankingService.rank(List.of(heavyRtx, oledSlim), entertainment, WEIGHTS, 5);
        assertThat(ranked.get(0).getProductId()).isEqualTo(290L);
    }

    @Test
    @DisplayName("Phone chơi game giãn phân bậc chip mạnh và chế độ nhỏ gọn ưu tiên màn hình <=6.35 inch")
    void shouldDifferentiateGamingChipsetsAndCompactScreens() {
        Product flagshipChip = Product.builder()
                .id(1L).name("Phone Flagship").brand("BrandA").price(17_000_000L)
                .avgRating(new BigDecimal("4.80")).reviewCount(20)
                .specs(Map.of("os", "Android 15", "ram", 12, "storage", 256, "battery", 5500, "chipset", "Snapdragon 8 Elite", "screen_size", 6.8, "refresh_rate", 144))
                .isActive(true).build();
        Product entryChip = Product.builder()
                .id(2L).name("Phone Entry").brand("BrandB").price(5_000_000L)
                .avgRating(new BigDecimal("4.50")).reviewCount(20)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 128, "battery", 5000, "chipset", "Unisoc T7250", "screen_size", 6.8, "refresh_rate", 120))
                .isActive(true).build();

        ExtractedCriteria gamer = new ExtractedCriteria();
        gamer.setCategoryCode("phone");
        gamer.setTarget("gamer");
        assertThat(rankingService.computeHardwareAndPersonaScore(flagshipChip, gamer))
                .isGreaterThan(rankingService.computeHardwareAndPersonaScore(entryChip, gamer) + 0.25);

        Product compactPhone = Product.builder()
                .id(3L).name("Galaxy S25 6.2").brand("Samsung").price(16_790_000L)
                .avgRating(new BigDecimal("4.80")).reviewCount(20)
                .specs(Map.of("os", "Android 15", "ram", 12, "storage", 256, "battery", 5000, "chipset", "Snapdragon 8 Elite", "screen_size", 6.2, "refresh_rate", 120))
                .isActive(true).build();
        ExtractedCriteria compactReq = new ExtractedCriteria();
        compactReq.setCategoryCode("phone");
        compactReq.setTarget("office");
        compactReq.setRequiredSpecs(Map.of("screen_size", "<=6.35"));
        assertThat(rankingService.computeHardwareAndPersonaScore(compactPhone, compactReq))
                .isGreaterThan(rankingService.computeHardwareAndPersonaScore(flagshipChip, compactReq));
    }

    @Test
    @DisplayName("CRITICAL #3: Tên máy 'OPPO A18', 'Galaxy A16', 'Vivobook M1502' không nhận nhầm chip Apple flagship")
    void shouldNotMisclassifyBudgetAndroidOrWindowsModelCodesAsAppleFlagshipChips() {
        ExtractedCriteria phoneReq = new ExtractedCriteria();
        phoneReq.setCategoryCode("phone");
        phoneReq.setTarget("office");

        Product oppoA18 = Product.builder()
                .id(101L).name("OPPO A18").brand("OPPO").price(3_290_000L)
                .avgRating(new BigDecimal("4.5")).reviewCount(10)
                .specs(Map.of("os", "Android 13", "ram", 4, "storage", 128, "battery", 5000,
                        "chipset", "MediaTek Helio G85", "screen_size", 6.56, "refresh_rate", 90))
                .isActive(true).build();
        Product galaxyA16 = Product.builder()
                .id(102L).name("Samsung Galaxy A16").brand("Samsung").price(3_990_000L)
                .avgRating(new BigDecimal("4.5")).reviewCount(10)
                .specs(Map.of("os", "Android 14", "ram", 4, "storage", 128, "battery", 5000,
                        "chipset", "MediaTek Helio G85", "screen_size", 6.56, "refresh_rate", 90))
                .isActive(true).build();
        Product baselineAndroid = Product.builder()
                .id(103L).name("Xiaomi Redmi Budget").brand("Xiaomi").price(3_290_000L)
                .avgRating(new BigDecimal("4.5")).reviewCount(10)
                .specs(Map.of("os", "Android 13", "ram", 4, "storage", 128, "battery", 5000,
                        "chipset", "MediaTek Helio G85", "screen_size", 6.56, "refresh_rate", 90))
                .isActive(true).build();
        Product realIphone16 = Product.builder()
                .id(104L).name("iPhone 16").brand("Apple").price(21_990_000L)
                .avgRating(new BigDecimal("4.5")).reviewCount(10)
                .specs(Map.of("os", "iOS 18", "ram", 4, "storage", 128, "battery", 5000,
                        "chipset", "Apple A18", "screen_size", 6.56, "refresh_rate", 90))
                .isActive(true).build();

        double oppoScore = rankingService.computeHardwareAndPersonaScore(oppoA18, phoneReq);
        double galaxyScore = rankingService.computeHardwareAndPersonaScore(galaxyA16, phoneReq);
        double baselineScore = rankingService.computeHardwareAndPersonaScore(baselineAndroid, phoneReq);
        double iphoneScore = rankingService.computeHardwareAndPersonaScore(realIphone16, phoneReq);

        assertThat(oppoScore).isEqualTo(baselineScore);
        assertThat(galaxyScore).isEqualTo(baselineScore);
        assertThat(iphoneScore).isGreaterThan(oppoScore);

        ExtractedCriteria laptopReq = new ExtractedCriteria();
        laptopReq.setCategoryCode("laptop");
        laptopReq.setTarget("office");

        Product vivobookM1502 = Product.builder()
                .id(201L).name("Asus Vivobook 15 M1502").brand("Asus").price(12_000_000L)
                .avgRating(new BigDecimal("4.5")).reviewCount(10)
                .specs(Map.of("ram", 8, "storage", 512, "cpu", "Intel Core i3"))
                .isActive(true).build();
        Product baselineLaptop = Product.builder()
                .id(202L).name("Asus Vivobook 15 X1502").brand("Asus").price(12_000_000L)
                .avgRating(new BigDecimal("4.5")).reviewCount(10)
                .specs(Map.of("ram", 8, "storage", 512, "cpu", "Intel Core i3"))
                .isActive(true).build();
        Product macbookM3 = Product.builder()
                .id(203L).name("MacBook Air M3").brand("Apple").price(27_000_000L)
                .avgRating(new BigDecimal("4.5")).reviewCount(10)
                .specs(Map.of("ram", 8, "storage", 512, "cpu", "Apple M3"))
                .isActive(true).build();

        double m1502Score = rankingService.computeHardwareAndPersonaScore(vivobookM1502, laptopReq);
        double x1502Score = rankingService.computeHardwareAndPersonaScore(baselineLaptop, laptopReq);
        double mbM3Score = rankingService.computeHardwareAndPersonaScore(macbookM3, laptopReq);

        assertThat(m1502Score).isEqualTo(x1502Score);
        assertThat(mbM3Score).isGreaterThan(m1502Score);
    }

    @Test
    @DisplayName("effectiveSpecScore phân biệt chất lượng phần cứng khi cả 2 đều đạt specMatchScore = 1.0")
    void shouldExposeEffectiveSpecScoreWhilePreservingExplicitSpecMatchScore() {
        Product strongLaptop = buildProduct(
                301L, "Asus Zenbook Ultra", 22_000_000L, new BigDecimal("4.7"),
                Map.of("ram", 16, "storage", 1024, "cpu", "Intel Core Ultra 7")
        );
        Product weakLaptop = buildProduct(
                302L, "Laptop Cơ Bản", 22_000_000L, new BigDecimal("4.7"),
                Map.of("ram", 16, "storage", 256, "cpu", "Intel Core i3")
        );

        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");
        criteria.setRequiredSpecs(Map.of("ram", ">=16"));

        List<RankedProduct> ranked = rankingService.rank(List.of(weakLaptop, strongLaptop), criteria, WEIGHTS, 5);

        assertThat(ranked).hasSize(2);
        assertThat(ranked.get(0).getProductId()).isEqualTo(301L);
        assertThat(ranked.get(0).getRankPosition()).isEqualTo(1);
        assertThat(ranked.get(0).getSpecMatchScore()).isEqualTo(1.0);
        assertThat(ranked.get(1).getSpecMatchScore()).isEqualTo(1.0);
        assertThat(ranked.get(0).getEffectiveSpecScore())
                .isGreaterThan(ranked.get(1).getEffectiveSpecScore());
    }

    private Product buildProduct(Long id, String name, Long price, BigDecimal avgRating, Map<String, Object> specs) {
        return Product.builder()
                .id(id)
                .name(name)
                .brand("BrandTest")
                .price(price)
                .avgRating(avgRating)
                .reviewCount(10)
                .specs(specs)
                .isActive(true)
                .build();
    }
}
