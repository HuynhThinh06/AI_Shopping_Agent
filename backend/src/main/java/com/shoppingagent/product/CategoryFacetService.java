package com.shoppingagent.product;

import com.shoppingagent.product.dto.CategoryFacetDTO;
import com.shoppingagent.product.dto.FacetOptionDTO;
import com.shoppingagent.shared.entity.CategoryAttribute;
import com.shoppingagent.shared.entity.Product;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Service quản lý siêu dữ liệu bộ lọc động (Metadata-Driven Facets) cho từng ngành hàng.
 * Phục vụ nguyên lý OCP (Open-Closed Principle): Cho phép mở rộng từ CSDL category_attributes
 * mà không cần sửa code giao diện Frontend.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CategoryFacetService {

    private final CategoryRepository categoryRepository;
    private final ProductRepository productRepository;

    private static final Set<String> CURATED_CORE_KEYS = Set.of(
            "cpu", "chipset", "ram", "battery", "screen_size", "weight",
            "refresh_rate", "camera", "rear_camera", "vga", "gpu"
    );

    /**
     * Lấy cấu hình các nhóm bộ lọc cho một ngành hàng cụ thể.
     *
     * @param categoryCode mã ngành hàng (vd: 'laptop', 'phone', 'tablet', ...)
     * @return Danh sách các nhóm bộ lọc động
     */
    @org.springframework.cache.annotation.Cacheable(value = "categoryFacets", key = "#categoryCode != null ? #categoryCode.trim().toLowerCase() : 'laptop'")
    public List<CategoryFacetDTO> getFacetsForCategory(String categoryCode) {
        String cleanCode = (categoryCode != null && !categoryCode.isBlank())
                ? categoryCode.trim().toLowerCase(Locale.ROOT)
                : "laptop";
        List<CategoryAttribute> attributes = categoryRepository.findByCategoryCodeAndFilterable(cleanCode);
        if (attributes == null) {
            attributes = List.of();
        }

        List<CategoryFacetDTO> facetGroups = new ArrayList<>();

        // 1. Nhóm Thương hiệu (Dynamic Data-Driven Brands từ DB)
        facetGroups.add(buildBrandFacetGroup(cleanCode));

        // 2. Nhóm Mức giá (Price Presets)
        facetGroups.add(buildPriceFacetGroup(cleanCode));

        boolean isPhone = "phone".equals(cleanCode);
        boolean isLaptop = "laptop".equals(cleanCode);

        if (isPhone || isLaptop) {
            // 3. Nhóm Chipset / CPU (Dynamic Processor Generations)
            facetGroups.add(buildChipsetFacetGroup(cleanCode));

            // 4. Nhóm Dung lượng RAM
            facetGroups.add(buildRamFacetGroup(cleanCode));

            // 5. Nhóm Tính năng & Tiện ích nổi bật (curated + thuộc tính mở rộng từ DB)
            facetGroups.add(buildFeatureFacetGroup(cleanCode, attributes));
        } else {
            // Ngành hàng động mới thêm (vd: tablet, smartwatch...): sinh facet hoàn toàn từ category_attributes & dữ liệu DB
            buildDynamicAttributeFacetGroups(cleanCode, attributes, facetGroups);
        }

        return facetGroups;
    }

    private CategoryFacetDTO buildPriceFacetGroup(String categoryCode) {
        List<FacetOptionDTO> options = new ArrayList<>();
        if ("phone".equals(categoryCode)) {
            options.add(FacetOptionDTO.builder().id("p1").label("< 5 triệu").min(0L).max(5000000L).build());
            options.add(FacetOptionDTO.builder().id("p2").label("5 - 10 triệu").min(5000000L).max(10000000L).build());
            options.add(FacetOptionDTO.builder().id("p3").label("10 - 15 triệu").min(10000000L).max(15000000L).build());
            options.add(FacetOptionDTO.builder().id("p4").label("15 - 20 triệu").min(15000000L).max(20000000L).build());
            options.add(FacetOptionDTO.builder().id("p5").label("Trên 20 triệu").min(20000000L).max(null).build());
        } else if ("laptop".equals(categoryCode)) {
            options.add(FacetOptionDTO.builder().id("p1").label("< 15 triệu").min(0L).max(15000000L).build());
            options.add(FacetOptionDTO.builder().id("p2").label("15 - 20 triệu").min(15000000L).max(20000000L).build());
            options.add(FacetOptionDTO.builder().id("p3").label("20 - 25 triệu").min(20000000L).max(25000000L).build());
            options.add(FacetOptionDTO.builder().id("p4").label("25 - 30 triệu").min(25000000L).max(30000000L).build());
            options.add(FacetOptionDTO.builder().id("p5").label("Trên 30 triệu").min(30000000L).max(null).build());
        } else {
            options.add(FacetOptionDTO.builder().id("p1").label("< 2 triệu").min(0L).max(2000000L).build());
            options.add(FacetOptionDTO.builder().id("p2").label("2 - 5 triệu").min(2000000L).max(5000000L).build());
            options.add(FacetOptionDTO.builder().id("p3").label("5 - 10 triệu").min(5000000L).max(10000000L).build());
            options.add(FacetOptionDTO.builder().id("p4").label("10 - 20 triệu").min(10000000L).max(20000000L).build());
            options.add(FacetOptionDTO.builder().id("p5").label("Trên 20 triệu").min(20000000L).max(null).build());
        }

        return CategoryFacetDTO.builder()
                .groupKey("price")
                .groupLabel("Mức giá")
                .filterType("preset")
                .options(options)
                .build();
    }

    private CategoryFacetDTO buildChipsetFacetGroup(String categoryCode) {
        List<FacetOptionDTO> options = new ArrayList<>();
        if ("phone".equals(categoryCode)) {
            options.add(FacetOptionDTO.builder()
                    .id("apple_a")
                    .label("Apple A-Series Bionic")
                    .queryPattern("apple\\s*a\\d+|bionic|\\ba1[5-9]\\s*(?:pro|bionic)\\b")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("snapdragon")
                    .label("Snapdragon (Qualcomm)")
                    .queryPattern("snapdragon|qualcomm|8 gen|7 gen|778|695|870|888")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("dimensity")
                    .label("MediaTek Dimensity / Helio")
                    .queryPattern("dimensity|helio|mediatek|mtk")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("exynos")
                    .label("Samsung Exynos")
                    .queryPattern("exynos")
                    .build());
        } else {
            // laptop
            options.add(FacetOptionDTO.builder()
                    .id("intel_ultra")
                    .label("Intel Core Ultra (AI Boost)")
                    .queryPattern("ultra|core ultra|125h|155h|165h")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("intel_core_i7_i9")
                    .label("Intel Core i7 / i9 / Core 7")
                    .queryPattern("i7|i9|core 7|13700|13620|13650|14700|14900|150u")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("intel_core_i5")
                    .label("Intel Core i5 / Core 5")
                    .queryPattern("i5|core 5|13420|13450|13500|12450|12500|1334u")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("intel_core_i3")
                    .label("Intel Core i3 / Core 3")
                    .queryPattern("i3|core 3|1215u|1315u")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("amd_ryzen")
                    .label("AMD Ryzen (5 / 7 / 8000 Series)")
                    .queryPattern("ryzen|amd|7535|7735|7840|8845")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("apple_m")
                    .label("Apple Silicon (M1 / M2 / M3 / M4)")
                    .queryPattern("apple\\s*m\\d|\\bm[1-5]\\s*(?:pro|max|ultra)?\\b")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("snapdragon")
                    .label("Snapdragon X Elite / Plus")
                    .queryPattern("snapdragon|x elite|x plus")
                    .build());
        }

        return CategoryFacetDTO.builder()
                .groupKey("chipset")
                .groupLabel("Thế hệ Chip xử lý")
                .filterType("multiselect")
                .options(options)
                .build();
    }

    private CategoryFacetDTO buildRamFacetGroup(String categoryCode) {
        List<FacetOptionDTO> options = new ArrayList<>();
        if ("phone".equals(categoryCode)) {
            for (String r : List.of("4GB", "6GB", "8GB", "12GB", "16GB")) {
                options.add(FacetOptionDTO.builder().id(r.toLowerCase()).label(r).queryPattern(r).build());
            }
        } else {
            for (String r : List.of("8GB", "16GB", "32GB", "64GB")) {
                options.add(FacetOptionDTO.builder().id(r.toLowerCase()).label(r).queryPattern(r).build());
            }
        }

        return CategoryFacetDTO.builder()
                .groupKey("ram")
                .groupLabel("Dung lượng RAM")
                .filterType("multiselect")
                .options(options)
                .build();
    }

    private CategoryFacetDTO buildFeatureFacetGroup(String categoryCode, List<CategoryAttribute> attributes) {
        List<FacetOptionDTO> options = new ArrayList<>();
        if ("phone".equals(categoryCode)) {
            options.add(FacetOptionDTO.builder()
                    .id("phone_camera")
                    .label("Camera xịn (≥ 50MP / OIS)")
                    .specKey("camera")
                    .operator(">=")
                    .value(50)
                    .queryPattern("50mp|108mp|200mp|ois")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("phone_battery")
                    .label("Pin trâu (≥ 5000 mAh)")
                    .specKey("battery")
                    .operator(">=")
                    .value(5000)
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("phone_amoled")
                    .label("Màn hình AMOLED / 120Hz")
                    .specKey("refresh_rate")
                    .queryPattern("amoled|120hz|oled")
                    .build());
        } else {
            // laptop
            options.add(FacetOptionDTO.builder()
                    .id("screen_high_hz")
                    .label("Màn hình tần số cao (≥ 90Hz / 120Hz)")
                    .specKey("refresh_rate")
                    .operator(">=")
                    .value(90)
                    .queryPattern("90hz|120hz|144hz|165hz")
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("screen_large")
                    .label("Màn hình lớn (≥ 15.6 inch)")
                    .specKey("screen_size")
                    .operator(">=")
                    .value(15.6)
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("screen_compact")
                    .label("Màn hình gọn nhẹ (≤ 14.0 inch)")
                    .specKey("screen_size")
                    .operator("<=")
                    .value(14.0)
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("pin_high")
                    .label("Pin dung lượng cao (≥ 50 Wh)")
                    .specKey("battery")
                    .operator(">=")
                    .value(50)
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("ultra_light")
                    .label("Mỏng nhẹ di động (≤ 1.5 kg)")
                    .specKey("weight")
                    .operator("<=")
                    .value(1.5)
                    .build());
            options.add(FacetOptionDTO.builder()
                    .id("discrete_gpu")
                    .label("Có Card đồ họa rời (RTX / GTX)")
                    .specKey("gpu")
                    .queryPattern("rtx|gtx|geforce|radeon rx|dedicated")
                    .build());
        }

        for (CategoryAttribute attr : attributes) {
            if (attr == null || attr.getAttributeKey() == null) continue;
            String key = attr.getAttributeKey().trim().toLowerCase(Locale.ROOT);
            if (CURATED_CORE_KEYS.contains(key)) continue;
            String label = attr.getAttributeLabel() != null && !attr.getAttributeLabel().isBlank()
                    ? attr.getAttributeLabel().trim()
                    : key;
            if ("boolean".equalsIgnoreCase(attr.getDataType())) {
                options.add(FacetOptionDTO.builder()
                        .id("attr_" + key)
                        .label(label)
                        .specKey(key)
                        .operator("==")
                        .value("true")
                        .build());
            }
        }

        return CategoryFacetDTO.builder()
                .groupKey("feature")
                .groupLabel("Tính năng & Tiện ích nổi bật")
                .filterType("multiselect")
                .options(options)
                .build();
    }

    private void buildDynamicAttributeFacetGroups(String categoryCode,
                                                  List<CategoryAttribute> attributes,
                                                  List<CategoryFacetDTO> facetGroups) {
        if (attributes == null || attributes.isEmpty()) {
            return;
        }
        List<Product> products = productRepository.findByCategoryCode(categoryCode);
        if (products == null) {
            products = List.of();
        }

        List<FacetOptionDTO> featureOptions = new ArrayList<>();
        for (CategoryAttribute attr : attributes) {
            if (attr == null || attr.getAttributeKey() == null || attr.getAttributeKey().isBlank()) continue;
            String key = attr.getAttributeKey().trim();
            String lowerKey = key.toLowerCase(Locale.ROOT);
            String label = (attr.getAttributeLabel() != null && !attr.getAttributeLabel().isBlank())
                    ? attr.getAttributeLabel().trim()
                    : key;
            String unitSuffix = (attr.getUnit() != null && !attr.getUnit().isBlank())
                    ? " (" + attr.getUnit().trim() + ")"
                    : "";

            if ("ram".equals(lowerKey)) {
                List<FacetOptionDTO> ramOpts = collectDistinctTextOptions(products, key, attr.getUnit());
                if (ramOpts.isEmpty()) {
                    for (String r : List.of("4GB", "8GB", "16GB")) {
                        ramOpts.add(FacetOptionDTO.builder().id(r.toLowerCase()).label(r).queryPattern(r).build());
                    }
                }
                facetGroups.add(CategoryFacetDTO.builder()
                        .groupKey("ram")
                        .groupLabel(label)
                        .filterType("multiselect")
                        .options(ramOpts)
                        .build());
                continue;
            }

            if ("chipset".equals(lowerKey) || "cpu".equals(lowerKey)) {
                List<FacetOptionDTO> chipOpts = collectDistinctTextOptions(products, key, null);
                if (!chipOpts.isEmpty()) {
                    facetGroups.add(CategoryFacetDTO.builder()
                            .groupKey("chipset")
                            .groupLabel(label)
                            .filterType("multiselect")
                            .options(chipOpts)
                            .build());
                }
                continue;
            }

            if ("boolean".equalsIgnoreCase(attr.getDataType())) {
                featureOptions.add(FacetOptionDTO.builder()
                        .id("attr_" + lowerKey)
                        .label("Có " + label)
                        .specKey(key)
                        .operator("==")
                        .value("true")
                        .build());
            } else if ("number".equalsIgnoreCase(attr.getDataType())) {
                Double medianVal = computeMedianNumericSpec(products, key);
                if (medianVal != null && medianVal > 0) {
                    String numText = (medianVal == Math.floor(medianVal))
                            ? String.valueOf(medianVal.longValue())
                            : String.valueOf(medianVal);
                    featureOptions.add(FacetOptionDTO.builder()
                            .id("attr_" + lowerKey)
                            .label(label + " ≥ " + numText + (attr.getUnit() != null ? " " + attr.getUnit().trim() : ""))
                            .specKey(key)
                            .operator(">=")
                            .value(medianVal)
                            .build());
                }
            } else {
                List<FacetOptionDTO> textOpts = collectDistinctTextOptions(products, key, null);
                for (FacetOptionDTO opt : textOpts) {
                    opt.setLabel(label + unitSuffix + ": " + opt.getLabel());
                    featureOptions.add(opt);
                }
            }
        }

        if (!featureOptions.isEmpty()) {
            facetGroups.add(CategoryFacetDTO.builder()
                    .groupKey("feature")
                    .groupLabel("Thuộc tính & Tiện ích nổi bật")
                    .filterType("multiselect")
                    .options(featureOptions)
                    .build());
        }
    }

    private List<FacetOptionDTO> collectDistinctTextOptions(List<Product> products, String specKey, String unit) {
        Set<String> seen = new LinkedHashSet<>();
        List<FacetOptionDTO> opts = new ArrayList<>();
        for (Product p : products) {
            Map<String, Object> specs = p.getSpecs();
            if (specs == null) continue;
            Object raw = specs.get(specKey);
            if (raw == null) continue;
            String val = String.valueOf(raw).trim();
            if (val.isEmpty()) continue;
            String dedupKey = val.toLowerCase(Locale.ROOT);
            if (!seen.add(dedupKey)) continue;
            String display = (unit != null && !unit.isBlank() && !val.toLowerCase(Locale.ROOT).contains(unit.trim().toLowerCase(Locale.ROOT)))
                    ? val + unit.trim()
                    : val;
            opts.add(FacetOptionDTO.builder()
                    .id((specKey + "_" + dedupKey).replaceAll("[^a-z0-9_]", "_"))
                    .label(display)
                    .specKey(specKey)
                    .operator("==")
                    .value(val)
                    .queryPattern(Pattern.quote(val))
                    .build());
            if (opts.size() >= 8) break;
        }
        return opts;
    }

    private Double computeMedianNumericSpec(List<Product> products, String specKey) {
        List<Double> nums = new ArrayList<>();
        for (Product p : products) {
            Map<String, Object> specs = p.getSpecs();
            if (specs == null) continue;
            Object raw = specs.get(specKey);
            if (raw instanceof Number n) {
                nums.add(n.doubleValue());
            } else if (raw != null) {
                try {
                    String s = String.valueOf(raw).replaceAll("[^0-9.]", "");
                    if (!s.isBlank()) nums.add(Double.parseDouble(s));
                } catch (NumberFormatException ignored) {}
            }
        }
        if (nums.isEmpty()) return null;
        nums.sort(Double::compareTo);
        return nums.get(nums.size() / 2);
    }

    private CategoryFacetDTO buildBrandFacetGroup(String categoryCode) {
        List<Object[]> brandCounts = productRepository.findBrandCountsByCategoryCode(categoryCode);
        List<FacetOptionDTO> options = new ArrayList<>();
        for (Object[] row : brandCounts) {
            if (row != null && row[0] != null) {
                String brand = row[0].toString().trim();
                Long count = row[1] instanceof Number ? ((Number) row[1]).longValue() : 0L;
                options.add(FacetOptionDTO.builder()
                        .id(brand.toLowerCase())
                        .label(brand + " (" + count + ")")
                        .queryPattern(brand.toLowerCase())
                        .build());
            }
        }
        return CategoryFacetDTO.builder()
                .groupKey("brand")
                .groupLabel("Thương hiệu")
                .filterType("multiselect")
                .options(options)
                .build();
    }
}
