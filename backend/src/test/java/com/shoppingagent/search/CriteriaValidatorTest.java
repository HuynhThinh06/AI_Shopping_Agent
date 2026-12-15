package com.shoppingagent.search;

import com.shoppingagent.search.dto.ExtractedCriteria;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CriteriaValidatorService — Kiểm thử lớp validate và chuẩn hóa ràng buộc nghiệp vụ")
class CriteriaValidatorTest {

    private CriteriaValidatorService validatorService;

    @BeforeEach
    void setUp() {
        validatorService = new CriteriaValidatorService();
    }

    @Test
    @DisplayName("Reset budgetMax hoặc budgetMin về null nếu <= 0")
    void shouldResetBudgetToNullWhenZeroOrNegative() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setBudgetMax(0L);
        criteria.setBudgetMin(-1000L);

        validatorService.validateAndNormalize(criteria);

        assertThat(criteria.getBudgetMax()).isNull();
        assertThat(criteria.getBudgetMin()).isNull();
    }

    @Test
    @DisplayName("Chuyển đổi đơn vị 'triệu' nếu LLM trả số nhỏ hơn 100k VNĐ (vd: 15 -> 15.000.000)")
    void shouldConvertMillionUnitsWhenBudgetTooSmall() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setBudgetMin(10L);
        criteria.setBudgetMax(25L);

        validatorService.validateAndNormalize(criteria);

        assertThat(criteria.getBudgetMin()).isEqualTo(10_000_000L);
        assertThat(criteria.getBudgetMax()).isEqualTo(25_000_000L);
    }

    @Test
    @DisplayName("Tự động hoán đổi khi budgetMin > budgetMax")
    void shouldSwapWhenBudgetMinGreaterThanBudgetMax() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setBudgetMin(20_000_000L);
        criteria.setBudgetMax(15_000_000L);

        validatorService.validateAndNormalize(criteria);

        assertThat(criteria.getBudgetMin()).isEqualTo(15_000_000L);
        assertThat(criteria.getBudgetMax()).isEqualTo(20_000_000L);
    }

    @Test
    @DisplayName("Giới hạn trần ngân sách nếu vượt quá 500 triệu VNĐ")
    void shouldCapBudgetWhenExceedingMaximumCeiling() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setBudgetMax(999_999_999L);

        validatorService.validateAndNormalize(criteria);

        assertThat(criteria.getBudgetMax()).isEqualTo(500_000_000L);
    }

    @Test
    @DisplayName("Chuẩn hóa requiredSpecs: xóa hậu tố đơn vị (GB, TB, mAh...) và loại bỏ key/value rỗng")
    void shouldCleanAndTrimRequiredSpecs() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        Map<String, String> specs = new HashMap<>();
        specs.put(" RAM ", " 16 GB ");
        specs.put("cpu", "");
        specs.put("   ", "validValue");
        specs.put("storage", " 1 TB ");
        specs.put("battery", " 5000 mAh ");
        criteria.setRequiredSpecs(specs);

        validatorService.validateAndNormalize(criteria);

        assertThat(criteria.getRequiredSpecs())
                .containsEntry("ram", "16")
                .containsEntry("storage", "1024")
                .containsEntry("battery", "5000")
                .doesNotContainKey("cpu")
                .doesNotContainKey("   ");
    }

    @Test
    @DisplayName("HIGH #8: Quy đổi chính xác đơn vị TB sang GB cho storage (>=2 TB -> >=2048, 1.5TB -> 1536)")
    void shouldConvertTerabyteStorageToGigabytes() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        Map<String, String> specs = new HashMap<>();
        specs.put("storage", ">= 2 TB");
        criteria.setRequiredSpecs(specs);

        validatorService.validateAndNormalize(criteria);
        assertThat(criteria.getRequiredSpecs()).containsEntry("storage", ">=2048");

        ExtractedCriteria decimalCriteria = new ExtractedCriteria();
        decimalCriteria.setRequiredSpecs(new HashMap<>(Map.of("storage", "1.5TB")));
        validatorService.validateAndNormalize(decimalCriteria);
        assertThat(decimalCriteria.getRequiredSpecs()).containsEntry("storage", "1536");
    }

    @Test
    @DisplayName("Chuẩn hóa target: trim và chuyển về chữ thường, chuyển rỗng thành null")
    void shouldNormalizeTarget() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setTarget("  STUDENT  ");

        validatorService.validateAndNormalize(criteria);
        assertThat(criteria.getTarget()).isEqualTo("student");

        criteria.setTarget("   ");
        validatorService.validateAndNormalize(criteria);
        assertThat(criteria.getTarget()).isNull();
    }

    @Test
    @DisplayName("Loại bỏ tính từ cảm quan (đẹp, khủng, trâu) khi bị gán nhầm vào numeric spec keys")
    void shouldDiscardQualitativeAdjectivesFromNumericSpecKeys() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        Map<String, String> specs = new HashMap<>();
        specs.put("screen_size", "đẹp");
        specs.put("battery", "trâu");
        specs.put("ram", ">=16");
        criteria.setRequiredSpecs(specs);

        validatorService.validateAndNormalize(criteria);

        assertThat(criteria.getRequiredSpecs())
                .doesNotContainKey("screen_size")
                .doesNotContainKey("battery")
                .containsEntry("ram", ">=16");
    }

    @Test
    @DisplayName("Fallback trích xuất trần ngân sách 'dưới 15 triệu' và camera '>=48' cho câu truy vấn điện thoại chụp ảnh đẹp")
    void shouldFallbackExtractBudgetAndPhoneCameraFromQueryText() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        Map<String, String> specs = new HashMap<>();
        specs.put("battery", ">=5000");
        criteria.setRequiredSpecs(specs);

        validatorService.validateAndNormalize(criteria, "điện thoại pin trâu chụp ảnh đẹp dưới 15 triệu");

        assertThat(criteria.getBudgetMax()).isEqualTo(15_000_000L);
        assertThat(criteria.getRequiredSpecs())
                .containsEntry("battery", ">=5000")
                .containsEntry("camera", ">=48");
        assertThat(criteria.getWeightSpec()).isGreaterThan(0.5);
    }

    @Test
    @DisplayName("Fallback trích xuất khoảng giá 'từ 15 đến 20 triệu'")
    void shouldFallbackExtractBudgetRangeFromQueryText() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");
        criteria.setRequiredSpecs(new HashMap<>());

        validatorService.validateAndNormalize(criteria, "laptop từ 15 đến 20 triệu");

        assertThat(criteria.getBudgetMin()).isEqualTo(15_000_000L);
        assertThat(criteria.getBudgetMax()).isEqualTo(20_000_000L);
    }

    @Test
    @DisplayName("Chuẩn hóa spec camera: xóa đơn vị MP và loại bỏ tính từ cảm quan")
    void shouldNormalizeCameraSpecAndDiscardQualitativeAdjectives() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        Map<String, String> specs = new HashMap<>();
        specs.put("camera", "50MP");
        criteria.setRequiredSpecs(specs);

        validatorService.validateAndNormalize(criteria);
        assertThat(criteria.getRequiredSpecs()).containsEntry("camera", "50");

        ExtractedCriteria invalid = new ExtractedCriteria();
        Map<String, String> invalidSpecs = new HashMap<>();
        invalidSpecs.put("camera", "đẹp");
        invalid.setRequiredSpecs(invalidSpecs);

        validatorService.validateAndNormalize(invalid);
        assertThat(invalid.getRequiredSpecs()).doesNotContainKey("camera");
    }

    @Test
    @DisplayName("Tự động nhận diện nhiều thương hiệu song song (vd: Samsung hay Xiaomi -> Samsung,Xiaomi)")
    void shouldDetectMultipleBrandsInSingleQuery() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setBrand("Samsung");

        validatorService.validateAndNormalize(criteria, "Nên mua điện thoại Samsung hay Xiaomi pin trâu tầm 10 triệu?");

        assertThat(criteria.getBrand()).isEqualTo("Samsung,Xiaomi");
    }

    @Test
    @DisplayName("Fallback nhận diện đầy đủ các thương hiệu đang bán mới (Motorola, Nubia, Nokia, SingPC)")
    void shouldDetectNewlyAddedCatalogBrands() {
        ExtractedCriteria moto = new ExtractedCriteria();
        moto.setCategoryCode("phone");
        validatorService.validateAndNormalize(moto, "tìm điện thoại motorola pin trâu");
        assertThat(moto.getBrand()).isEqualTo("Motorola");

        ExtractedCriteria nubia = new ExtractedCriteria();
        nubia.setCategoryCode("phone");
        validatorService.validateAndNormalize(nubia, "Nubia V80 giá tốt");
        assertThat(nubia.getBrand()).isEqualTo("Nubia");

        ExtractedCriteria nokia = new ExtractedCriteria();
        nokia.setCategoryCode("phone");
        validatorService.validateAndNormalize(nokia, "nokia bền bỉ");
        assertThat(nokia.getBrand()).isEqualTo("Nokia");

        ExtractedCriteria singpc = new ExtractedCriteria();
        singpc.setCategoryCode("laptop");
        validatorService.validateAndNormalize(singpc, "laptop singpc giá rẻ");
        assertThat(singpc.getBrand()).isEqualTo("SingPC");
    }

    @Test
    @DisplayName("Giữ nguyên weightPrice/weightRating/weightSpec = null khi chưa có ưu tiên từ truy vấn để dùng trọng số Admin DB")
    void shouldKeepWeightsNullWhenAllWeightsAreNull() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setWeightPrice(null);
        criteria.setWeightRating(null);
        criteria.setWeightSpec(null);

        validatorService.validateAndNormalize(criteria, "Laptop văn phòng mỏng nhẹ dưới 20 triệu");

        assertThat(criteria.getWeightPrice()).isNull();
        assertThat(criteria.getWeightRating()).isNull();
        assertThat(criteria.getWeightSpec()).isNull();
    }

    @Test
    @DisplayName("Xóa trọng số mặc định do LLM tự điền trên câu truy vấn trung tính để trọng số Admin DB luôn có hiệu lực")
    void shouldClearUnpromptedLlmWeightsOnNeutralQuery() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setWeightPrice(0.35);
        criteria.setWeightRating(0.20);
        criteria.setWeightSpec(0.45);

        validatorService.validateAndNormalize(criteria, "Laptop lập trình dưới 25 triệu");

        assertThat(criteria.getWeightPrice()).isNull();
        assertThat(criteria.getWeightRating()).isNull();
        assertThat(criteria.getWeightSpec()).isNull();
    }

    @Test
    @DisplayName("Giữ và chuẩn hóa trọng số về tổng 1.0 khi người dùng nhấn mạnh rõ tiêu chí ưu tiên (rẻ/tiết kiệm)")
    void shouldKeepAndNormalizeExplicitPriorityWeights() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setWeightPrice(0.7);
        criteria.setWeightRating(0.2);
        criteria.setWeightSpec(0.3);

        validatorService.validateAndNormalize(criteria, "Laptop giá rẻ tiết kiệm dưới 15 triệu");

        assertThat(criteria.getWeightPrice()).isNotNull();
        assertThat(criteria.getWeightRating()).isNotNull();
        assertThat(criteria.getWeightSpec()).isNotNull();
        double sum = criteria.getWeightPrice() + criteria.getWeightRating() + criteria.getWeightSpec();
        assertThat(sum).isCloseTo(1.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(criteria.getWeightPrice()).isGreaterThan(criteria.getWeightSpec());
    }

    @Test
    @DisplayName("Phủ định hãng ('ngoại trừ Asus'): xóa brand nếu LLM gán nhầm Asus và đưa vào excludedBrands")
    void shouldStripNegatedBrandAndPopulateExcludedBrandsWhenLlmSetsBrand() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");
        criteria.setBrand("Asus");

        validatorService.validateAndNormalize(criteria, "Laptop lập trình dưới 25 triệu ngoại trừ Asus");

        assertThat(criteria.getBrand()).isNull();
        assertThat(criteria.getExcludedBrands()).containsExactly("Asus");
    }

    @Test
    @DisplayName("Phủ định hãng ('không lấy Asus'): fallback không được phép tự gán brand='Asus'")
    void shouldExtractExcludedBrandWithoutFallbackForKhongLayAsus() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");
        criteria.setBrand(null);

        validatorService.validateAndNormalize(criteria, "Laptop không lấy Asus dưới 25 triệu");

        assertThat(criteria.getBrand()).isNull();
        assertThat(criteria.getExcludedBrands()).containsExactly("Asus");
    }

    @Test
    @DisplayName("Phủ định nhiều hãng ('không lấy Acer và HP'): đưa đủ cả 2 hãng vào excludedBrands")
    void shouldExtractMultipleExcludedBrands() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");

        validatorService.validateAndNormalize(criteria, "Laptop văn phòng không lấy Acer và HP dưới 20 triệu");

        assertThat(criteria.getBrand()).isNull();
        assertThat(criteria.getExcludedBrands()).containsExactly("Acer", "HP");
    }

    @Test
    @DisplayName("Kết hợp hãng mong muốn và hãng loại trừ ('Laptop Dell dưới 25 triệu ngoại trừ Asus')")
    void shouldKeepPositiveBrandWhenDifferentExcludedBrandSpecified() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");

        validatorService.validateAndNormalize(criteria, "Laptop Dell dưới 25 triệu ngoại trừ Asus");

        assertThat(criteria.getBrand()).isEqualTo("Dell");
        assertThat(criteria.getExcludedBrands()).containsExactly("Asus");
    }

    @Test
    @DisplayName("Không nhận diện nhầm từ 'programming' thành dòng 'ROG' (Asus)")
    void shouldNotMatchRogSubstringInsideProgrammingWord() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");

        validatorService.validateAndNormalize(criteria, "Laptop programming RAM 16GB");

        assertThat(criteria.getBrand()).isNull();
        assertThat(criteria.getExcludedBrands()).isEmpty();
    }

    @Test
    @DisplayName("Điện thoại văn phòng: loại bỏ weight kiểu laptop, suy luận target='office', bổ sung storage>=128 và battery>=4000")
    void shouldNormalizeOfficePhoneQuerySafely() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setRequiredSpecs(new HashMap<>(Map.of("weight", "<=1.5")));
        criteria.setWeightPrice(0.35);
        criteria.setWeightRating(0.20);
        criteria.setWeightSpec(0.45);

        validatorService.validateAndNormalize(criteria, "Điện thoại phù hợp cho dân văn phòng");

        assertThat(criteria.getTarget()).isEqualTo("office");
        assertThat(criteria.getRequiredSpecs())
                .doesNotContainKey("weight")
                .doesNotContainKey("ram")
                .containsEntry("storage", ">=128")
                .containsEntry("battery", ">=4000");
        assertThat(criteria.getWeightPrice()).isNull();
        assertThat(criteria.getWeightRating()).isNull();
        assertThat(criteria.getWeightSpec()).isNull();
    }

    @Test
    @DisplayName("Điện thoại chơi game: điều chỉnh RAM>=16 bị dính từ laptop về >=8 và bổ sung refresh_rate>=120")
    void shouldAdjustPhoneGamerSpecsFromLaptopBleed() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setRequiredSpecs(new HashMap<>(Map.of("ram", ">=16")));

        validatorService.validateAndNormalize(criteria, "Điện thoại chơi game mượt dưới 12 triệu");

        assertThat(criteria.getTarget()).isEqualTo("gamer");
        assertThat(criteria.getBudgetMax()).isEqualTo(12_000_000L);
        assertThat(criteria.getRequiredSpecs())
                .containsEntry("ram", ">=8")
                .containsEntry("refresh_rate", ">=120");
    }

    @Test
    @DisplayName("Điện thoại cục gạch cho người già dưới 1 triệu: gán target='basic' và không ép cấu hình smartphone")
    void shouldNotInjectSmartphoneSpecsForFeaturePhoneQuery() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setBudgetMax(1_000_000L);
        criteria.setRequiredSpecs(new HashMap<>());

        validatorService.validateAndNormalize(criteria, "Điện thoại cục gạch cho người già dưới 1 triệu");

        assertThat(criteria.getTarget()).isEqualTo("basic");
        assertThat(criteria.getRequiredSpecs()).isEmpty();
        assertThat(DeviceClassificationHelper.wantsFeaturePhone("Điện thoại cục gạch cho người già dưới 1 triệu", criteria)).isTrue();
    }

    @Test
    @DisplayName("Người lớn tuổi dùng YouTube/Zalo: giữ target='elderly', yêu cầu màn hình to >=6.6 inch, pin >=5000mAh và KHÔNG phải cục gạch")
    void shouldExtractSmartphoneCriteriaForElderlyAppUsers() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");

        validatorService.validateAndNormalize(criteria, "Điện thoại cho người lớn tuổi xem YouTube gọi Zalo");

        assertThat(criteria.getTarget()).isEqualTo("elderly");
        assertThat(DeviceClassificationHelper.wantsFeaturePhone("Điện thoại cho người lớn tuổi xem YouTube gọi Zalo", criteria)).isFalse();
        assertThat(criteria.getRequiredSpecs())
                .containsEntry("screen_size", ">=6.6")
                .containsEntry("battery", ">=5000");
    }

    @Test
    @DisplayName("Xem phim giải trí: sửa lỗi LLM gán nhầm 'designer' thành 'entertainment' và bổ sung tiêu chí màn hình + pin")
    void shouldCorrectDesignerToEntertainmentForMovieQueries() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setTarget("designer");

        validatorService.validateAndNormalize(criteria, "Điện thoại xem phim giải trí");

        assertThat(criteria.getTarget()).isEqualTo("entertainment");
        assertThat(criteria.getRequiredSpecs())
                .containsEntry("screen_size", ">=6.5")
                .containsEntry("battery", ">=5000")
                .containsEntry("refresh_rate", ">=90");
    }

    @Test
    @DisplayName("Lướt mạng xã hội (TikTok, Facebook): gán target='social' và tiêu chí màn mượt + pin + bộ nhớ")
    void shouldExtractSocialMediaPersonaAndSpecs() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");

        validatorService.validateAndNormalize(criteria, "Điện thoại lướt TikTok Facebook");

        assertThat(criteria.getTarget()).isEqualTo("social");
        assertThat(criteria.getRequiredSpecs())
                .containsEntry("refresh_rate", ">=90")
                .containsEntry("battery", ">=5000")
                .containsEntry("storage", ">=128");
    }

    @Test
    @DisplayName("Người dùng nhiều vs người dùng ít: phân biệt heavy_user (pin >=5500, 128GB) và light_user (pin >=4500)")
    void shouldDifferentiateHeavyUserAndLightUserPersonas() {
        ExtractedCriteria heavy = new ExtractedCriteria();
        heavy.setCategoryCode("phone");
        validatorService.validateAndNormalize(heavy, "Điện thoại cho người dùng nhiều chạy Grab");
        assertThat(heavy.getTarget()).isEqualTo("heavy_user");
        assertThat(heavy.getRequiredSpecs())
                .containsEntry("battery", ">=5500")
                .containsEntry("storage", ">=128");

        ExtractedCriteria light = new ExtractedCriteria();
        light.setCategoryCode("phone");
        validatorService.validateAndNormalize(light, "Điện thoại cho người dùng ít nhu cầu cơ bản");
        assertThat(light.getTarget()).isEqualTo("light_user");
        assertThat(light.getRequiredSpecs())
                .containsEntry("battery", ">=4500")
                .doesNotContainKey("storage");
    }

    @Test
    @DisplayName("Ngân sách 'tầm 15 triệu': gán targetBudget=15M và khoảng tiệm cận [10.5M, 17.25M] thay vì rẻ nhất thắng")
    void shouldExtractTargetBudgetRangeForAroundQueries() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setBudgetMax(15_000_000L);

        validatorService.validateAndNormalize(criteria, "Điện thoại tầm 15 triệu cho người đi làm");

        assertThat(criteria.getTarget()).isEqualTo("office");
        assertThat(criteria.getTargetBudget()).isEqualTo(15_000_000L);
        assertThat(criteria.getBudgetMin()).isEqualTo(10_500_000L);
        assertThat(criteria.getBudgetMax()).isEqualTo(17_250_000L);
    }

    @Test
    @DisplayName("Laptop chơi game: tự động bổ sung vga='card rời', ram>=16, refresh_rate>=120")
    void shouldEnforceDiscreteGpuForGamingLaptop() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");

        validatorService.validateAndNormalize(criteria, "Laptop chơi game dưới 30 triệu");

        assertThat(criteria.getTarget()).isEqualTo("gamer");
        assertThat(criteria.getBudgetMax()).isEqualTo(30_000_000L);
        assertThat(criteria.getTargetBudget()).isNull();
        assertThat(criteria.getRequiredSpecs())
                .containsEntry("ram", ">=16")
                .containsEntry("refresh_rate", ">=120")
                .containsEntry("vga", "card rời");
    }

    @Test
    @DisplayName("Tiện ích nhỏ gọn cầm 1 tay và sạc siêu nhanh: áp screen_size<=6.35 và charging>=65")
    void shouldExtractCompactAndSuperFastChargingModifiers() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");

        validatorService.validateAndNormalize(criteria, "Điện thoại nhỏ gọn cầm 1 tay sạc siêu nhanh");

        assertThat(criteria.getRequiredSpecs())
                .containsEntry("screen_size", "<=6.35")
                .containsEntry("charging", ">=65");
    }

    @Test
    @DisplayName("Từ chứa chữ 'k' ('khoảng', 'MacBook') không chặn chuẩn hóa ngân sách triệu; hậu tố '50k' giữ nguyên đơn vị VNĐ")
    void shouldNormalizeMillionUnitUnlessNumericKSuffixPresent() {
        ExtractedCriteria approxCriteria = new ExtractedCriteria();
        approxCriteria.setBudgetMax(15L);
        validatorService.validateAndNormalize(approxCriteria, "Laptop khoảng 15 triệu");
        assertThat(approxCriteria.getTargetBudget()).isEqualTo(15_000_000L);
        assertThat(approxCriteria.getBudgetMax()).isEqualTo(17_250_000L);

        ExtractedCriteria macCriteria = new ExtractedCriteria();
        macCriteria.setBudgetMax(15L);
        validatorService.validateAndNormalize(macCriteria, "MacBook 15");
        assertThat(macCriteria.getBudgetMax()).isEqualTo(15_000_000L);

        ExtractedCriteria explicitVndCriteria = new ExtractedCriteria();
        explicitVndCriteria.setBudgetMax(50_000L);
        validatorService.validateAndNormalize(explicitVndCriteria, "Tai nghe giá 50k");
        assertThat(explicitVndCriteria.getBudgetMax()).isEqualTo(50_000L);
    }
}
