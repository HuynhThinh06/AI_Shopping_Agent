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
        specs.put("storage", " 512 GB ");
        criteria.setRequiredSpecs(specs);

        validatorService.validateAndNormalize(criteria);

        assertThat(criteria.getRequiredSpecs())
                .containsEntry("ram", "16")
                .containsEntry("storage", "512")
                .doesNotContainKey("cpu")
                .doesNotContainKey("   ");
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
    @DisplayName("HIGH #8: Quy đổi đơn vị storage TB sang GB chuẩn xác ('1TB' -> '1024', '>= 2 TB' -> '>=2048')")
    void shouldConvertTerabyteStorageToGigabytes() {
        ExtractedCriteria c1 = new ExtractedCriteria();
        c1.setRequiredSpecs(Map.of("storage", "1TB"));
        validatorService.validateAndNormalize(c1);
        assertThat(c1.getRequiredSpecs()).containsEntry("storage", "1024");

        ExtractedCriteria c2 = new ExtractedCriteria();
        c2.setRequiredSpecs(Map.of("storage", ">= 2 TB"));
        validatorService.validateAndNormalize(c2);
        assertThat(c2.getRequiredSpecs()).containsEntry("storage", ">=2048");
    }
}
