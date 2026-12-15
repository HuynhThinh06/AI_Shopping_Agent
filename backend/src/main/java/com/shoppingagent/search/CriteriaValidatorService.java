package com.shoppingagent.search;

import com.shoppingagent.search.dto.ExtractedCriteria;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class CriteriaValidatorService {

    private static final long MAX_BUDGET = 500_000_000L; // 500 triệu VNĐ

    private static final Pattern EXPLICIT_WEIGHT_PRIORITY_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}])(?:"
                    + "rẻ|siêu rẻ|giá rẻ|giá mềm|giá tốt|giá thấp|tiết kiệm|ngon bổ rẻ|ưu tiên giá|phải chăng|bình dân|"
                    + "không quan trọng giá|giá không thành vấn đề|không thành vấn đề|mạnh nhất|cấu hình khủng|cấu hình cao nhất|cấu hình mạnh nhất|ưu tiên cấu hình|hiệu năng cao nhất|"
                    + "chụp ảnh đẹp|chụp hình đẹp|camera đẹp|camera xịn|chụp ảnh nét|chụp đêm|quay phim đẹp|"
                    + "bền|bền bỉ|uy tín|review tốt|đánh giá cao|đánh giá tốt|ưu tiên đánh giá|chất lượng tốt nhất"
                    + ")(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern BUDGET_RANGE_MILLION_PATTERN = Pattern.compile(
            "(?:từ|khoảng|tầm)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)?\\s*(?:đến|tới|-|~)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)(?=\\s|$|[,.;!?])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern BUDGET_UPPER_MILLION_PATTERN = Pattern.compile(
            "(?:dưới|<=|<|tối đa|không quá)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)(?=\\s|$|[,.;!?])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern BUDGET_AROUND_MILLION_PATTERN = Pattern.compile(
            "(?<!dưới\\s)(?<!trên\\s)(?<!tối\\sđa\\s)(?:tầm|khoảng|loanh quanh|cỡ)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)(?=\\s|$|[,.;!?])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern BUDGET_LOWER_MILLION_PATTERN = Pattern.compile(
            "(?:trên|>=|>)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)(?=\\s|$|[,.;!?])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    /**
     * Tự động kiểm tra và chuẩn hóa dữ liệu bị lỗi do LLM sinh ra.
     * @param criteria Dữ liệu thô từ LLM
     */
    public void validateAndNormalize(ExtractedCriteria criteria) {
        validateAndNormalize(criteria, null);
    }

    /**
     * Tự động kiểm tra và chuẩn hóa dữ liệu từ LLM kết hợp câu truy vấn gốc.
     * @param criteria Dữ liệu thô từ LLM
     * @param queryText Câu truy vấn gốc của người dùng
     */
    public void validateAndNormalize(ExtractedCriteria criteria, String queryText) {
        if (criteria == null) return;

        normalizeBrand(criteria, queryText);
        normalizeBudgets(criteria, queryText);
        normalizeTarget(criteria, queryText);
        normalizeSpecs(criteria, queryText);
        normalizeWeights(criteria, queryText);
    }

    private boolean hasExplicitWeightPriority(String queryText) {
        return queryText != null && EXPLICIT_WEIGHT_PRIORITY_PATTERN.matcher(queryText).find();
    }

    private void normalizeWeights(ExtractedCriteria criteria, String queryText) {
        Double p = criteria.getWeightPrice();
        Double r = criteria.getWeightRating();
        Double s = criteria.getWeightSpec();

        // Giữ nguyên null nếu LLM không trích xuất trọng số để RankingService áp dụng trọng số từ Admin DB
        if (p == null && r == null && s == null) {
            return;
        }

        // Nếu câu truy vấn trung tính (không nhấn mạnh ưu tiên giá/cấu hình/đánh giá),
        // xóa trọng số mặc định do LLM tự điền để bộ trọng số Admin DB luôn có hiệu lực
        if (queryText != null && !queryText.isBlank() && !hasExplicitWeightPriority(queryText)) {
            criteria.setWeightPrice(null);
            criteria.setWeightRating(null);
            criteria.setWeightSpec(null);
            log.info("Cleared unprompted LLM weights for neutral query so Admin DB ranking_weights apply");
            return;
        }

        double wp = (p != null && !Double.isNaN(p) && p >= 0) ? p : 0.0;
        double wr = (r != null && !Double.isNaN(r) && r >= 0) ? r : 0.0;
        double ws = (s != null && !Double.isNaN(s) && s >= 0) ? s : 0.0;

        double sum = wp + wr + ws;
        if (sum <= 0) {
            criteria.setWeightPrice(null);
            criteria.setWeightRating(null);
            criteria.setWeightSpec(null);
            return;
        }

        if (Math.abs(sum - 1.0) > 0.001) {
            double normP = Math.round((wp / sum) * 100.0) / 100.0;
            double normR = Math.round((wr / sum) * 100.0) / 100.0;
            double normS = Math.max(0.0, Math.round((1.0 - normP - normR) * 100.0) / 100.0);
            criteria.setWeightPrice(normP);
            criteria.setWeightRating(normR);
            criteria.setWeightSpec(normS);
            log.info("Normalized weights to sum 1.0: price={}, rating={}, spec={}",
                    criteria.getWeightPrice(), criteria.getWeightRating(), criteria.getWeightSpec());
        } else {
            criteria.setWeightPrice(wp);
            criteria.setWeightRating(wr);
            criteria.setWeightSpec(ws);
        }
    }

    private void normalizeBudgets(ExtractedCriteria criteria) {
        normalizeBudgets(criteria, null);
    }

    private void normalizeBudgets(ExtractedCriteria criteria, String queryText) {
        Long min = criteria.getBudgetMin();
        Long max = criteria.getBudgetMax();

        // 1. Reset ngân sách <= 0 về null
        if (min != null && min <= 0) {
            criteria.setBudgetMin(null);
            min = null;
        }
        if (max != null && max <= 0) {
            criteria.setBudgetMax(null);
            max = null;
        }

        // 2. Kiểm tra ngữ cảnh đơn vị tiền tệ từ câu truy vấn (nếu có)
        // Nếu người dùng đã chỉ định rõ đơn vị VNĐ/đồng/đ cho giá trị cụ thể (ví dụ 50.000 VNĐ với min/max >= 1.000), giữ nguyên
        boolean hasExplicitVnd = false;
        if (queryText != null) {
            String q = queryText.toLowerCase();
            hasExplicitVnd = q.contains("vnđ") || q.contains("vnd") || q.contains("đồng") || q.contains(" đ")
                    || Pattern.compile("\\d\\s*k(?![\\p{L}0-9])").matcher(q).find();
        }

        // LLM đôi khi quên nhân với 1.000.000 khi khách dùng số rút gọn theo đơn vị triệu (vd: 15 thay vì 15.000.000 khi khách nói 15 củ / 15 triệu)
        if (min != null && min > 0 && min < 100_000L) {
            if (!(hasExplicitVnd && min >= 1_000L)) {
                criteria.setBudgetMin(min * 1_000_000L);
                log.info("Normalized budgetMin from {} to {}", min, criteria.getBudgetMin());
            }
        }
        if (max != null && max > 0 && max < 100_000L) {
            if (!(hasExplicitVnd && max >= 1_000L)) {
                criteria.setBudgetMax(max * 1_000_000L);
                log.info("Normalized budgetMax from {} to {}", max, criteria.getBudgetMax());
            }
        }

        // Cập nhật lại sau khi nhân
        min = criteria.getBudgetMin();
        max = criteria.getBudgetMax();

        // 2b. Fallback trích xuất ngân sách & phân biệt "tầm/khoảng X triệu" vs ngưỡng cứng từ câu truy vấn tiếng Việt
        if (queryText != null && !queryText.isBlank()) {
            Matcher rangeMatcher = BUDGET_RANGE_MILLION_PATTERN.matcher(queryText);
            boolean matchedRange = rangeMatcher.find();
            if (matchedRange && min == null && max == null) {
                Long parsedMin = parseMillionValue(rangeMatcher.group(1));
                Long parsedMax = parseMillionValue(rangeMatcher.group(2));
                if (parsedMin != null) {
                    criteria.setBudgetMin(parsedMin);
                    min = parsedMin;
                }
                if (parsedMax != null) {
                    criteria.setBudgetMax(parsedMax);
                    max = parsedMax;
                }
                if (parsedMin != null || parsedMax != null) {
                    log.info("Fallback extracted budget range [{}, {}] from queryText", min, max);
                }
            }

            Matcher upperMatcher = BUDGET_UPPER_MILLION_PATTERN.matcher(queryText);
            boolean hasExplicitUpper = upperMatcher.find();
            Matcher lowerMatcher = BUDGET_LOWER_MILLION_PATTERN.matcher(queryText);
            boolean hasExplicitLower = lowerMatcher.find();

            if (!matchedRange && !hasExplicitUpper && !hasExplicitLower) {
                Matcher aroundMatcher = BUDGET_AROUND_MILLION_PATTERN.matcher(queryText);
                if (aroundMatcher.find()) {
                    Long aroundVal = parseMillionValue(aroundMatcher.group(1));
                    if (aroundVal != null && aroundVal > 0) {
                        criteria.setTargetBudget(aroundVal);
                        if (min == null || (max != null && Math.abs(max - aroundVal) <= 500_000L)) {
                            min = Math.round(aroundVal * 0.70);
                            max = Math.round(aroundVal * 1.15);
                            criteria.setBudgetMin(min);
                            criteria.setBudgetMax(max);
                            log.info("Normalized around-budget {} into targetBudget={} and range [{}, {}]",
                                    aroundVal, aroundVal, min, max);
                        }
                    }
                }
            }

            if (!matchedRange && max == null && hasExplicitUpper) {
                Long parsedMax = parseMillionValue(upperMatcher.group(1));
                if (parsedMax != null) {
                    criteria.setBudgetMax(parsedMax);
                    max = parsedMax;
                    log.info("Fallback extracted budgetMax={} from queryText", max);
                }
            }

            if (!matchedRange && min == null && hasExplicitLower) {
                Long parsedMin = parseMillionValue(lowerMatcher.group(1));
                if (parsedMin != null) {
                    criteria.setBudgetMin(parsedMin);
                    min = parsedMin;
                    log.info("Fallback extracted budgetMin={} from queryText", min);
                }
            }
        }

        // 3. Khách nói "từ 20 đến 10 triệu", LLM gán nhầm Min/Max -> tự động hoán đổi
        if (min != null && max != null && min > max) {
            criteria.setBudgetMin(max);
            criteria.setBudgetMax(min);
            log.info("Swapped budget Min/Max: {} - {}", max, min);
            min = criteria.getBudgetMin();
            max = criteria.getBudgetMax();
        }

        // 4. Giới hạn trần ngân sách hợp lý
        if (max != null && max > MAX_BUDGET) {
            criteria.setBudgetMax(MAX_BUDGET);
            log.info("Capped budgetMax from {} to {}", max, MAX_BUDGET);
        }
    }

    private static Long parseMillionValue(String rawNumber) {
        if (rawNumber == null || rawNumber.isBlank()) {
            return null;
        }
        try {
            double val = Double.parseDouble(rawNumber.trim().replace(',', '.'));
            long vnd = Math.round(val * 1_000_000.0);
            return vnd > 0 ? vnd : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static final java.util.Set<String> NUMERIC_SPEC_KEYS = java.util.Set.of(
            "ram", "storage", "battery", "weight", "screen_size", "refresh_rate", "camera", "charging"
    );

    private void normalizeSpecs(ExtractedCriteria criteria) {
        normalizeSpecs(criteria, null);
    }

    private void normalizeSpecs(ExtractedCriteria criteria, String queryText) {
        if (criteria.getRequiredSpecs() == null) {
            criteria.setRequiredSpecs(new HashMap<>());
        }

        Map<String, String> cleanedSpecs = new HashMap<>();
        for (Map.Entry<String, String> entry : criteria.getRequiredSpecs().entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();

            if (key != null && !key.isBlank() && val != null && !val.isBlank()) {
                String cleanKey = key.trim().toLowerCase();
                String trimmedVal = val.trim();

                // Quy đổi TB -> GB cho trường storage (vd: "1TB" -> "1024", ">= 2 TB" -> ">=2048")
                if ("storage".equals(cleanKey)
                        && trimmedVal.matches("(?i)^(?:>=|<=|>|<)?\\s*[0-9]+(?:\\.[0-9]+)?\\s*TB$")) {
                    String op = trimmedVal.replaceAll("^(>=|<=|>|<)?\\s*.*$", "$1");
                    String numPart = trimmedVal.replaceAll("^(?:>=|<=|>|<)?\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(?i)TB$", "$1");
                    double gb = Double.parseDouble(numPart) * 1024.0;
                    String gbStr = (Math.floor(gb) == gb)
                            ? String.valueOf((long) gb)
                            : java.math.BigDecimal.valueOf(gb).stripTrailingZeros().toPlainString();
                    trimmedVal = (op != null ? op : "") + gbStr;
                }

                // Xóa các đơn vị bị dính vào do LLM sinh ra, ví dụ: "16GB" -> "16", "120Hz" -> "120", "50MP" -> "50", "65W" -> "65"
                String cleanVal = trimmedVal.replaceAll("(?i)\\s*(GB|TB|mAh|Wh|inch|Hz|kg|MP|W)$", "").trim();

                // Kiểm tra thuộc tính định lượng số học: nếu không parse được thành số thì loại bỏ để tránh hỏng query SQL
                if (NUMERIC_SPEC_KEYS.contains(cleanKey)) {
                    String testNum = cleanVal.replaceAll("^(>=|<=|>|<)\\s*", "").trim();
                    try {
                        Double.parseDouble(testNum);
                        cleanedSpecs.put(cleanKey, cleanVal);
                        if (!cleanVal.equals(val)) {
                            log.info("Normalized numeric spec [{}] from '{}' to '{}'", cleanKey, val, cleanVal);
                        }
                    } catch (NumberFormatException e) {
                        log.warn("Discarded invalid non-numeric spec for numeric key [{}]: '{}' (raw: '{}')", cleanKey, cleanVal, val);
                    }
                } else {
                    cleanedSpecs.put(cleanKey, cleanVal);
                    if (!cleanVal.equals(val)) {
                        log.info("Normalized spec [{}] from '{}' to '{}'", cleanKey, val, cleanVal);
                    }
                }
            }
        }

        // Loại bỏ weight kiểu laptop (kg) bị LLM gán nhầm vào phone
        boolean isPhoneCategory = "phone".equalsIgnoreCase(criteria.getCategoryCode());
        if (isPhoneCategory && cleanedSpecs.containsKey("weight")) {
            Double weightVal = DeviceClassificationHelper.parseFirstDouble(cleanedSpecs.get("weight"));
            String qLower = queryText != null ? queryText.toLowerCase(Locale.ROOT) : "";
            boolean explicitGram = qLower.contains("gram") || qLower.contains(" g ");
            if (weightVal != null && weightVal <= 5.0 && !explicitGram) {
                cleanedSpecs.remove("weight");
                log.info("Removed laptop-style weight spec from phone query");
            }
        }

        // Tránh laptop-bleed: phone + gamer thường chỉ cần RAM >= 8GB nếu khách không nói rõ 16GB
        if (isPhoneCategory && "gamer".equals(criteria.getTarget()) && cleanedSpecs.containsKey("ram")) {
            Double ramVal = DeviceClassificationHelper.parseFirstDouble(cleanedSpecs.get("ram"));
            String qLower = queryText != null ? queryText.toLowerCase(Locale.ROOT) : "";
            boolean explicit16 = qLower.contains("16gb") || qLower.contains("16 gb") || qLower.contains("ram 16");
            if (ramVal != null && ramVal >= 16.0 && !explicit16) {
                String prevRam = cleanedSpecs.get("ram");
                cleanedSpecs.put("ram", ">=8");
                log.info("Relaxed phone gamer RAM spec from '{}' to '>=8'", prevRam);
            }
        }

        // Bổ sung ngưỡng cấu hình nền cho điện thoại theo đối tượng & tiện ích bổ sung
        if (isPhoneCategory && queryText != null && !queryText.isBlank()
                && !DeviceClassificationHelper.wantsFeaturePhone(queryText, criteria)) {
            Long budgetMax = criteria.getBudgetMax();
            String target = criteria.getTarget();
            String qLower = queryText.toLowerCase(Locale.ROOT);
            if ("office".equals(target) || "business".equals(target)) {
                if (budgetMax == null || budgetMax >= 4_500_000L) {
                    cleanedSpecs.putIfAbsent("storage", ">=128");
                }
                cleanedSpecs.putIfAbsent("battery", ">=4000");
            } else if ("student".equals(target)) {
                cleanedSpecs.putIfAbsent("battery", ">=4500");
                if (budgetMax == null || budgetMax >= 5_000_000L) {
                    cleanedSpecs.putIfAbsent("storage", ">=128");
                }
            } else if ("elderly".equals(target)) {
                cleanedSpecs.putIfAbsent("screen_size", ">=6.6");
                cleanedSpecs.putIfAbsent("battery", ">=5000");
            } else if ("heavy_user".equals(target)) {
                cleanedSpecs.putIfAbsent("battery", ">=5500");
                if (budgetMax == null || budgetMax >= 4_500_000L) {
                    cleanedSpecs.putIfAbsent("storage", ">=128");
                }
            } else if ("light_user".equals(target)) {
                cleanedSpecs.putIfAbsent("battery", ">=4500");
            } else if ("entertainment".equals(target)) {
                cleanedSpecs.putIfAbsent("screen_size", ">=6.5");
                cleanedSpecs.putIfAbsent("battery", ">=5000");
                cleanedSpecs.putIfAbsent("refresh_rate", ">=90");
            } else if ("social".equals(target)) {
                cleanedSpecs.putIfAbsent("refresh_rate", ">=90");
                cleanedSpecs.putIfAbsent("battery", ">=5000");
                if (budgetMax == null || budgetMax >= 4_500_000L) {
                    cleanedSpecs.putIfAbsent("storage", ">=128");
                }
            } else if ("gamer".equals(target)) {
                cleanedSpecs.putIfAbsent("ram", ">=8");
                cleanedSpecs.putIfAbsent("refresh_rate", ">=120");
            }

            if (qLower.contains("nhỏ gọn") || qLower.contains("cầm 1 tay")
                    || qLower.contains("bỏ túi") || qLower.contains("màn hình nhỏ")) {
                cleanedSpecs.put("screen_size", "<=6.35");
            }
            if (qLower.contains("sạc siêu nhanh")) {
                cleanedSpecs.putIfAbsent("charging", ">=65");
            } else if (qLower.contains("sạc nhanh")) {
                cleanedSpecs.putIfAbsent("charging", ">=45");
            }
        } else if ("laptop".equalsIgnoreCase(criteria.getCategoryCode()) && queryText != null && !queryText.isBlank()) {
            String target = criteria.getTarget();
            if ("gamer".equals(target)) {
                cleanedSpecs.putIfAbsent("ram", ">=16");
                cleanedSpecs.putIfAbsent("refresh_rate", ">=120");
                cleanedSpecs.putIfAbsent("vga", "card rời");
            } else if ("entertainment".equals(target) || "elderly".equals(target)) {
                cleanedSpecs.putIfAbsent("screen_size", ">=15");
            } else if ("heavy_user".equals(target)) {
                cleanedSpecs.putIfAbsent("ram", ">=16");
                cleanedSpecs.putIfAbsent("battery", ">=55");
            } else if (("student".equals(target) || "light_user".equals(target) || "social".equals(target))
                    && cleanedSpecs.isEmpty()) {
                cleanedSpecs.put("ram", ">=8");
            }
        }

        // Fallback trích xuất tiêu chí camera cho điện thoại khi người dùng nhấn mạnh chụp ảnh đẹp
        if (isPhoneCategory && queryText != null && !queryText.isBlank()) {
            String qLower = queryText.toLowerCase(Locale.ROOT);
            boolean wantsGoodCamera = qLower.contains("chụp ảnh đẹp")
                    || qLower.contains("chụp hình đẹp")
                    || qLower.contains("camera đẹp")
                    || qLower.contains("camera xịn")
                    || qLower.contains("chụp ảnh nét")
                    || qLower.contains("chụp đêm")
                    || qLower.contains("quay phim đẹp");
            if (wantsGoodCamera) {
                if (!cleanedSpecs.containsKey("camera")) {
                    cleanedSpecs.put("camera", ">=48");
                    log.info("Fallback added phone camera spec '>=48' from queryText");
                }
                boolean emphasizesCheap = qLower.contains("rẻ") || qLower.contains("giá mềm") || qLower.contains("tiết kiệm");
                if (!emphasizesCheap && (criteria.getWeightSpec() == null || criteria.getWeightSpec() <= 0.45)) {
                    criteria.setWeightSpec(0.55);
                    criteria.setWeightPrice(0.25);
                    criteria.setWeightRating(0.20);
                }
            }
        }

        // Điều chỉnh thông số Pin thực tế:
        // MacBook dùng chip Apple Silicon (ARM) tiêu thụ điện năng cực thấp, 35-50Wh đã chạy được 15-18 tiếng thực tế ("dùng cả ngày").
        // Nếu LLM gán pin >= 60Wh (chuẩn của laptop Windows x86) cho MacBook, ta chuẩn hóa về >= 35Wh để không loại nhầm MacBook Neo/Air.
        boolean isMacBook = "MacBook".equalsIgnoreCase(criteria.getBrand()) 
                || "Apple".equalsIgnoreCase(criteria.getBrand())
                || ("laptop".equalsIgnoreCase(criteria.getCategoryCode()) && criteria.getBrand() != null && criteria.getBrand().toLowerCase().contains("mac"));
        
        if (isMacBook && cleanedSpecs.containsKey("battery")) {
            String bVal = cleanedSpecs.get("battery");
            String numStr = bVal.replaceAll("^(>=|<=|>|<)\\s*", "").trim();
            try {
                double valNum = Double.parseDouble(numStr);
                if (valNum >= 45.0) {
                    cleanedSpecs.put("battery", ">=35");
                    log.info("Adjusted battery spec for MacBook from '{}' to '>=35' Wh (ARM energy efficiency)", bVal);
                }
            } catch (NumberFormatException ignored) {}
        }

        criteria.setRequiredSpecs(cleanedSpecs);
    }

    private static final String BRAND_TOKEN_REGEX =
            "(?:mac\\s*book|mac\\s+m\\d*|apple|iphone|vivobook|zenbook|asus|rog|tuf|thinkpad|ideapad|legion|loq|lenovo|inspiron|vostro|xps|latitude|dell|pavilion|envy|spectre|victus|omnibook|probook|elitebook|hp|aspire|predator|nitro|acer|msi|galaxy|samsung|redmi|poco|xiaomi|oppo|vivo|realme|honor|motorola|moto|nokia|tecno|nubia|nothing\\s+phone|nothing|masstel|singpc|mac)";

    private static final Pattern BRAND_TOKEN_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}])(" + BRAND_TOKEN_REGEX + ")(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern NEGATED_BRAND_CLAUSE_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}])"
                    + "(?:không phải|không lấy|không mua|không chọn|không thích|không dùng|ngoại trừ|loại trừ|trừ hãng|trừ|tránh|bỏ qua|except|exclude|not)"
                    + "\\s+(?:(?:hãng|thương hiệu|dòng|máy|laptop|điện thoại|phone)\\s+)*"
                    + "(" + BRAND_TOKEN_REGEX
                    + "(?:\\s*(?:,|và|hoặc|hay|với|/|\\+)\\s*(?:hãng\\s+|thương hiệu\\s+|dòng\\s+|laptop\\s+|điện thoại\\s+)?" + BRAND_TOKEN_REGEX + ")*)"
                    + "(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private void normalizeBrand(ExtractedCriteria criteria, String queryText) {
        String catCode = criteria.getCategoryCode();
        Map<String, String> excludedDedup = new LinkedHashMap<>();

        // 1. Thu thập excludedBrands do LLM trích xuất
        if (criteria.getExcludedBrands() != null) {
            for (String rawExcluded : criteria.getExcludedBrands()) {
                String canonical = canonicalizeBrand(rawExcluded, catCode);
                if (canonical != null) {
                    excludedDedup.putIfAbsent(canonical.toLowerCase(), canonical);
                }
            }
        }

        // 2. Bóc tách các cụm phủ định thương hiệu trực tiếp từ queryText để chống sai sót từ LLM
        String positiveQuery = queryText != null ? queryText : "";
        if (queryText != null && !queryText.isBlank()) {
            Matcher clauseMatcher = NEGATED_BRAND_CLAUSE_PATTERN.matcher(queryText);
            StringBuilder remaining = new StringBuilder();
            int lastEnd = 0;
            while (clauseMatcher.find()) {
                remaining.append(queryText, lastEnd, clauseMatcher.start()).append(" ");
                lastEnd = clauseMatcher.end();
                String negatedBrandsChunk = clauseMatcher.group(1);
                Matcher tokenMatcher = BRAND_TOKEN_PATTERN.matcher(negatedBrandsChunk);
                while (tokenMatcher.find()) {
                    String canonical = canonicalizeBrand(tokenMatcher.group(1), catCode);
                    if (canonical != null) {
                        excludedDedup.putIfAbsent(canonical.toLowerCase(), canonical);
                    }
                }
            }
            remaining.append(queryText, lastEnd, queryText.length());
            positiveQuery = remaining.toString();
        }

        List<String> normalizedExcluded = new ArrayList<>(excludedDedup.values());
        criteria.setExcludedBrands(normalizedExcluded);

        // 3. Phát hiện các thương hiệu mong muốn CHỈ trên phần positiveQuery (đã loại bỏ các cụm phủ định)
        String q = positiveQuery.toLowerCase();
        LinkedHashSet<String> detectedBrands = new LinkedHashSet<>();
        if (q.contains("macbook") || q.contains("mac book") || q.contains("mac m")
                || (q.contains("apple") && "laptop".equalsIgnoreCase(catCode))) {
            detectedBrands.add("MacBook");
        }
        if (q.contains("iphone") || (q.contains("apple") && "phone".equalsIgnoreCase(catCode))) {
            detectedBrands.add("iPhone");
        }
        if (q.contains("asus") || q.contains("vivobook") || q.contains("zenbook")
                || Pattern.compile("(?<![\\p{L}0-9])(rog|tuf)(?![\\p{L}0-9])").matcher(q).find()) {
            detectedBrands.add("Asus");
        }
        if (q.contains("dell") || q.contains("xps") || q.contains("inspiron") || q.contains("vostro") || q.contains("latitude")) {
            detectedBrands.add("Dell");
        }
        if (Pattern.compile("(?<![\\p{L}0-9])(hp|pavilion|envy|spectre|victus|omnibook|probook|elitebook)(?![\\p{L}0-9])").matcher(q).find()) {
            detectedBrands.add("HP");
        }
        if (q.contains("lenovo") || q.contains("thinkpad") || q.contains("ideapad") || q.contains("legion")
                || Pattern.compile("(?<![\\p{L}0-9])loq(?![\\p{L}0-9])").matcher(q).find()) {
            detectedBrands.add("Lenovo");
        }
        if (q.contains("acer") || q.contains("aspire") || q.contains("predator") || q.contains("nitro")) {
            detectedBrands.add("Acer");
        }
        if (Pattern.compile("(?<![\\p{L}0-9])msi(?![\\p{L}0-9])").matcher(q).find()) {
            detectedBrands.add("MSI");
        }
        if (q.contains("samsung") || q.contains("galaxy")) {
            detectedBrands.add("Samsung");
        }
        if (q.contains("xiaomi") || q.contains("redmi") || q.contains("poco")) {
            detectedBrands.add("Xiaomi");
        }
        if (q.contains("oppo")) {
            detectedBrands.add("OPPO");
        }
        if (q.contains("vivo")) {
            detectedBrands.add("Vivo");
        }
        if (q.contains("realme")) {
            detectedBrands.add("realme");
        }
        if (q.contains("honor")) {
            detectedBrands.add("HONOR");
        }
        if (q.contains("motorola") || Pattern.compile("(?<![\\p{L}0-9])moto(?![\\p{L}0-9])").matcher(q).find()) {
            detectedBrands.add("Motorola");
        }
        if (q.contains("nokia")) {
            detectedBrands.add("Nokia");
        }
        if (q.contains("tecno")) {
            detectedBrands.add("Tecno");
        }
        if (q.contains("nubia")) {
            detectedBrands.add("Nubia");
        }
        if (q.contains("nothing phone")
                || ("phone".equalsIgnoreCase(catCode) && Pattern.compile("(?<![\\p{L}0-9])nothing(?![\\p{L}0-9])").matcher(q).find())) {
            detectedBrands.add("Nothing");
        }
        if (q.contains("masstel")) {
            detectedBrands.add("Masstel");
        }
        if (q.contains("singpc")) {
            detectedBrands.add("SingPC");
        }

        detectedBrands.removeIf(candidate -> isBrandExcluded(candidate, normalizedExcluded));

        if (detectedBrands.size() >= 2) {
            String joined = String.join(",", detectedBrands);
            criteria.setBrand(joined);
            log.info("Detected multiple brands from positive query: '{}'", joined);
            if (!normalizedExcluded.isEmpty()) {
                log.info("Normalized excludedBrands: {}", normalizedExcluded);
            }
            return;
        }

        // 4. Chuẩn hóa brand từ LLM và loại bỏ bất kỳ hãng nào nằm trong excludedBrands
        String b = criteria.getBrand();
        List<String> normalized = new ArrayList<>();
        if (b != null && !b.isBlank()) {
            for (String part : b.split(",")) {
                String canonical = canonicalizeBrand(part, catCode);
                if (canonical == null) continue;
                if (isBrandExcluded(canonical, normalizedExcluded)) {
                    log.warn("Cleared brand '{}' because it conflicts with excludedBrands {}", canonical, normalizedExcluded);
                    continue;
                }
                if (!normalized.contains(canonical)) {
                    normalized.add(canonical);
                }
            }
        }

        // 5. Fallback trích xuất thương hiệu từ positiveQuery nếu LLM chưa trích xuất hoặc đã bị lọc xung đột
        if (normalized.isEmpty() && detectedBrands.size() == 1) {
            normalized.add(detectedBrands.iterator().next());
        }

        if (!normalized.isEmpty()) {
            String finalBrand = String.join(",", normalized);
            criteria.setBrand(finalBrand);
            log.info("Normalized brand: '{}'", finalBrand);
        } else {
            criteria.setBrand(null);
        }

        if (!normalizedExcluded.isEmpty()) {
            log.info("Normalized excludedBrands: {}", normalizedExcluded);
        }
    }

    private String canonicalizeBrand(String raw, String catCode) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim().replaceAll("\\s+", " ");
        String lower = clean.toLowerCase();

        if (lower.equals("apple") || lower.equals("mac") || lower.equals("macbook")
                || lower.equals("mac book") || lower.matches("mac\\s+m\\d*")) {
            if ("laptop".equalsIgnoreCase(catCode)) {
                return "MacBook";
            } else if ("phone".equalsIgnoreCase(catCode)) {
                return "iPhone";
            }
            return !lower.equals("apple") ? "MacBook" : "Apple";
        }
        if (lower.equals("iphone")) {
            return "iPhone";
        }
        if (lower.equals("asus") || lower.equals("vivobook") || lower.equals("zenbook") || lower.equals("rog") || lower.equals("tuf")) {
            return "Asus";
        }
        if (lower.equals("dell") || lower.equals("inspiron") || lower.equals("vostro") || lower.equals("xps") || lower.equals("latitude")) {
            return "Dell";
        }
        if (lower.equals("hp") || lower.equals("pavilion") || lower.equals("envy") || lower.equals("spectre")
                || lower.equals("victus") || lower.equals("omnibook") || lower.equals("probook") || lower.equals("elitebook")) {
            return "HP";
        }
        if (lower.equals("lenovo") || lower.equals("thinkpad") || lower.equals("ideapad") || lower.equals("legion") || lower.equals("loq")) {
            return "Lenovo";
        }
        if (lower.equals("acer") || lower.equals("aspire") || lower.equals("predator") || lower.equals("nitro")) {
            return "Acer";
        }
        if (lower.equals("msi")) {
            return "MSI";
        }
        if (lower.equals("samsung") || lower.equals("galaxy")) {
            return "Samsung";
        }
        if (lower.equals("xiaomi") || lower.equals("redmi") || lower.equals("poco")) {
            return "Xiaomi";
        }
        if (lower.equals("oppo")) {
            return "OPPO";
        }
        if (lower.equals("vivo")) {
            return "Vivo";
        }
        if (lower.equals("realme")) {
            return "realme";
        }
        if (lower.equals("honor")) {
            return "HONOR";
        }
        if (lower.equals("motorola") || lower.equals("moto")) {
            return "Motorola";
        }
        if (lower.equals("nokia")) {
            return "Nokia";
        }
        if (lower.equals("tecno")) {
            return "Tecno";
        }
        if (lower.equals("nubia")) {
            return "Nubia";
        }
        if (lower.equals("nothing") || lower.equals("nothing phone")) {
            return "Nothing";
        }
        if (lower.equals("masstel")) {
            return "Masstel";
        }
        if (lower.equals("singpc")) {
            return "SingPC";
        }
        return clean;
    }

    private boolean isBrandExcluded(String brand, List<String> excludedBrands) {
        if (brand == null || brand.isBlank() || excludedBrands == null || excludedBrands.isEmpty()) {
            return false;
        }
        String b = brand.trim().toLowerCase();
        for (String ex : excludedBrands) {
            if (ex == null || ex.isBlank()) continue;
            String e = ex.trim().toLowerCase();
            if (b.equals(e) || b.contains(e) || e.contains(b)) {
                return true;
            }
            boolean bApple = b.equals("apple") || b.equals("macbook") || b.equals("mac") || b.equals("iphone");
            boolean eApple = e.equals("apple") || e.equals("macbook") || e.equals("mac") || e.equals("iphone");
            if (bApple && eApple) {
                return true;
            }
        }
        return false;
    }

    private void normalizeTarget(ExtractedCriteria criteria, String queryText) {
        if (criteria.getTarget() != null) {
            String target = criteria.getTarget().trim().toLowerCase(Locale.ROOT);
            criteria.setTarget(target.isBlank() ? null : target);
        }

        if (queryText == null || queryText.isBlank()) {
            return;
        }

        String q = queryText.toLowerCase(Locale.ROOT);

        // Sửa lỗi LLM gán nhầm "xem phim"/"giải trí" thành "designer"
        if ("designer".equals(criteria.getTarget())
                && (q.contains("xem phim") || q.contains("giải trí") || q.contains("netflix") || q.contains("cày phim"))
                && !(q.contains("đồ họa") || q.contains("thiết kế") || q.contains("render")
                || q.contains("dựng phim") || q.contains("3d") || q.contains("edit video") || q.contains("photoshop"))) {
            criteria.setTarget("entertainment");
            log.info("Corrected target from 'designer' to 'entertainment' for movie/entertainment query");
        }

        // Phân biệt người lớn tuổi dùng smartphone vs người cần máy cục gạch cơ bản
        if ("elderly".equals(criteria.getTarget()) && DeviceClassificationHelper.wantsFeaturePhone(queryText, criteria)) {
            criteria.setTarget("basic");
            log.info("Normalized feature-phone elderly query target from 'elderly' to 'basic'");
        }

        if (criteria.getTarget() == null) {
            boolean isPhone = "phone".equalsIgnoreCase(criteria.getCategoryCode());
            boolean explicitBasic = q.contains("cục gạch") || q.contains("phím bấm") || q.contains("bàn phím")
                    || q.contains("chỉ nghe gọi") || q.contains("nghe gọi cơ bản") || q.contains("máy phụ nghe gọi")
                    || (isPhone && criteria.getBudgetMax() != null && criteria.getBudgetMax() <= 2_000_000L
                    && !DeviceClassificationHelper.hasSmartphoneAppSignals(queryText));

            if (explicitBasic) {
                criteria.setTarget("basic");
            } else if (q.contains("người già") || q.contains("người lớn tuổi") || q.contains("ông bà")
                    || q.contains("bố mẹ lớn tuổi") || q.contains("cho bố mẹ") || q.contains("cho ba mẹ")
                    || q.contains("cho cha mẹ") || q.contains("cho mẹ") || q.contains("cho bố") || q.contains("cho ba")) {
                criteria.setTarget("elderly");
            } else if (q.contains("chơi game") || q.contains("chiến game")
                    || q.contains("gaming") || q.contains("game thủ")
                    || q.contains("pubg") || q.contains("liên quân") || q.contains("genshin")) {
                criteria.setTarget("gamer");
            } else if (q.contains("lập trình") || q.contains("developer")
                    || q.contains("học it") || q.contains("làm it")
                    || Pattern.compile("(?<![\\p{L}0-9])code(?![\\p{L}0-9])").matcher(q).find()) {
                criteria.setTarget("developer");
            } else if (q.contains("đồ họa") || q.contains("thiết kế")
                    || q.contains("dựng phim") || q.contains("edit video") || q.contains("render")
                    || q.contains("photoshop") || q.contains("premiere")) {
                criteria.setTarget("designer");
            } else if (q.contains("xem phim") || q.contains("giải trí") || q.contains("netflix")
                    || q.contains("cày phim") || q.contains("coi phim") || q.contains("xem youtube")) {
                criteria.setTarget("entertainment");
            } else if (q.contains("mạng xã hội") || q.contains("mxh") || q.contains("tiktok")
                    || q.contains("facebook") || q.contains("instagram") || q.contains("threads")
                    || q.contains("lướt web") || q.contains("đọc báo") || q.contains("lướt fb")) {
                criteria.setTarget("social");
            } else if (q.contains("dùng nhiều") || q.contains("sử dụng nhiều") || q.contains("dùng liên tục")
                    || q.contains("cường độ cao") || q.contains("chạy grab") || q.contains("shipper")
                    || q.contains("tài xế công nghệ") || q.contains("chạy xe công nghệ")
                    || q.contains("livestream") || q.contains("đa nhiệm nặng")) {
                criteria.setTarget("heavy_user");
            } else if (q.contains("dùng ít") || q.contains("ít sử dụng") || q.contains("ít dùng")
                    || q.contains("nhu cầu cơ bản") || q.contains("dùng cơ bản")
                    || q.contains("dùng nhẹ") || q.contains("máy phụ")) {
                criteria.setTarget("light_user");
            } else if (q.contains("doanh nhân") || q.contains("công tác")) {
                criteria.setTarget("business");
            } else if (q.contains("văn phòng") || q.contains("công sở")
                    || q.contains("đi làm") || q.contains("nhân viên")) {
                criteria.setTarget("office");
            } else if (q.contains("sinh viên") || q.contains("học sinh")
                    || q.contains("học online") || q.contains("đi học")) {
                criteria.setTarget("student");
            } else if (isPhone && (q.contains("chụp ảnh đẹp") || q.contains("chụp hình đẹp")
                    || q.contains("camera đẹp") || q.contains("camera xịn")
                    || q.contains("chụp ảnh nét") || q.contains("chụp đêm")
                    || q.contains("quay phim đẹp") || q.contains("quay vlog"))) {
                criteria.setTarget("photography");
            }
        }
    }
}
