package com.shoppingagent.search;

import com.shoppingagent.search.dto.ExtractedCriteria;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class CriteriaValidatorService {

    private static final long MAX_BUDGET = 500_000_000L; // 500 triệu VNĐ

    private static final Pattern BUDGET_RANGE_MILLION_PATTERN = Pattern.compile(
            "(?:từ|khoảng)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)?\\s*(?:đến|tới|-|~)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)(?=\\s|$|[,.;!?])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern BUDGET_UPPER_MILLION_PATTERN = Pattern.compile(
            "(?:dưới|<=|<|tối đa|không quá|tầm|khoảng)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:triệu|tr|củ|chai)(?=\\s|$|[,.;!?])",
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
        normalizeSpecs(criteria, queryText);
        normalizeTarget(criteria);
        normalizeWeights(criteria);
    }

    private void normalizeWeights(ExtractedCriteria criteria) {
        Double p = criteria.getWeightPrice();
        Double r = criteria.getWeightRating();
        Double s = criteria.getWeightSpec();

        if (p == null) p = 0.35;
        if (r == null) r = 0.20;
        if (s == null) s = 0.45;

        double sum = p + r + s;
        if (sum > 0 && Math.abs(sum - 1.0) > 0.001) {
            criteria.setWeightPrice(Math.round((p / sum) * 100.0) / 100.0);
            criteria.setWeightRating(Math.round((r / sum) * 100.0) / 100.0);
            criteria.setWeightSpec(Math.round((s / sum) * 100.0) / 100.0);
            log.info("Normalized weights to sum 1.0: price={}, rating={}, spec={}", 
                criteria.getWeightPrice(), criteria.getWeightRating(), criteria.getWeightSpec());
        } else if (sum == 0) {
            criteria.setWeightPrice(0.35);
            criteria.setWeightRating(0.20);
            criteria.setWeightSpec(0.45);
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
            hasExplicitVnd = q.contains("vnđ") || q.contains("vnd") || q.contains("đồng") || q.contains(" đ") || q.contains("k");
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

        // 2b. Fallback trích xuất ngân sách từ câu truy vấn tiếng Việt nếu LLM bỏ sót
        if (queryText != null && !queryText.isBlank()) {
            boolean matchedRange = false;
            if (min == null && max == null) {
                Matcher rangeMatcher = BUDGET_RANGE_MILLION_PATTERN.matcher(queryText);
                if (rangeMatcher.find()) {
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
                    matchedRange = parsedMin != null || parsedMax != null;
                    if (matchedRange) {
                        log.info("Fallback extracted budget range [{}, {}] from queryText", min, max);
                    }
                }
            }

            if (!matchedRange && max == null) {
                Matcher upperMatcher = BUDGET_UPPER_MILLION_PATTERN.matcher(queryText);
                if (upperMatcher.find()) {
                    Long parsedMax = parseMillionValue(upperMatcher.group(1));
                    if (parsedMax != null) {
                        criteria.setBudgetMax(parsedMax);
                        max = parsedMax;
                        log.info("Fallback extracted budgetMax={} from queryText", max);
                    }
                }
            }

            if (!matchedRange && min == null) {
                Matcher lowerMatcher = BUDGET_LOWER_MILLION_PATTERN.matcher(queryText);
                if (lowerMatcher.find()) {
                    Long parsedMin = parseMillionValue(lowerMatcher.group(1));
                    if (parsedMin != null) {
                        criteria.setBudgetMin(parsedMin);
                        min = parsedMin;
                        log.info("Fallback extracted budgetMin={} from queryText", min);
                    }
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
            "ram", "storage", "battery", "weight", "screen_size", "refresh_rate", "camera"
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
                // Xóa các đơn vị bị dính vào do LLM sinh ra, ví dụ: "16GB" -> "16", "120Hz" -> "120", "50MP" -> "50"
                String cleanVal = val.trim().replaceAll("(?i)\\s*(GB|TB|mAh|Wh|inch|Hz|kg|MP)$", "").trim();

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

        // Fallback trích xuất tiêu chí camera cho điện thoại khi người dùng nhấn mạnh chụp ảnh đẹp
        if ("phone".equalsIgnoreCase(criteria.getCategoryCode()) && queryText != null && !queryText.isBlank()) {
            String qLower = queryText.toLowerCase();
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

    private void normalizeBrand(ExtractedCriteria criteria, String queryText) {
        String b = criteria.getBrand();
        String q = queryText != null ? queryText.toLowerCase() : "";
        String catCode = criteria.getCategoryCode();

        // 0. Phát hiện nhiều thương hiệu trong cùng câu hỏi (vd: "điện thoại Samsung hay Xiaomi pin trâu")
        java.util.LinkedHashSet<String> detectedBrands = new java.util.LinkedHashSet<>();
        if (q.contains("macbook") || q.contains("mac book") || q.contains("mac m")
                || (q.contains("apple") && "laptop".equalsIgnoreCase(catCode))) {
            detectedBrands.add("MacBook");
        }
        if (q.contains("iphone") || (q.contains("apple") && "phone".equalsIgnoreCase(catCode))) {
            detectedBrands.add("iPhone");
        }
        if (q.contains("asus") || q.contains("vivobook") || q.contains("zenbook") || q.contains("rog")
                || Pattern.compile("(?<![\\p{L}0-9])tuf(?![\\p{L}0-9])").matcher(q).find()) {
            detectedBrands.add("Asus");
        }
        if (q.contains("dell") || q.contains("xps") || q.contains("inspiron") || q.contains("vostro")) {
            detectedBrands.add("Dell");
        }
        if (Pattern.compile("(?<![\\p{L}0-9])(hp|pavilion|envy|spectre|victus|omnibook|probook|elitebook)(?![\\p{L}0-9])").matcher(q).find()) {
            detectedBrands.add("HP");
        }
        if (q.contains("lenovo") || q.contains("thinkpad") || q.contains("ideapad") || q.contains("legion") || q.contains("loq")) {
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

        if (detectedBrands.size() >= 2) {
            String joined = String.join(",", detectedBrands);
            criteria.setBrand(joined);
            log.info("Detected multiple brands from queryText: '{}'", joined);
            return;
        }

        // 1. Fallback trích xuất thương hiệu từ queryText nếu LLM chưa trích xuất được
        if ((b == null || b.isBlank()) && detectedBrands.size() == 1) {
            b = detectedBrands.iterator().next();
        }

        // 2. Chuẩn hóa tên thương hiệu đồng bộ với DB
        if (b != null && !b.isBlank()) {
            String[] parts = b.split(",");
            java.util.List<String> normalized = new java.util.ArrayList<>();
            for (String part : parts) {
                String clean = part.trim();
                if (clean.isEmpty()) continue;
                if (clean.equalsIgnoreCase("apple") || clean.equalsIgnoreCase("mac") || clean.equalsIgnoreCase("macbook")) {
                    if ("laptop".equalsIgnoreCase(catCode)) {
                        clean = "MacBook";
                    } else if ("phone".equalsIgnoreCase(catCode)) {
                        clean = "iPhone";
                    }
                } else if (clean.equalsIgnoreCase("thinkpad") || clean.equalsIgnoreCase("ideapad") || clean.equalsIgnoreCase("legion")) {
                    clean = "Lenovo";
                } else if (clean.equalsIgnoreCase("vivobook") || clean.equalsIgnoreCase("zenbook") || clean.equalsIgnoreCase("rog")) {
                    clean = "Asus";
                } else if (clean.equalsIgnoreCase("redmi")) {
                    clean = "Xiaomi";
                } else if (clean.equalsIgnoreCase("honor")) {
                    clean = "HONOR";
                } else if (clean.equalsIgnoreCase("vivo")) {
                    clean = "Vivo";
                } else if (clean.equalsIgnoreCase("oppo")) {
                    clean = "OPPO";
                } else if (clean.equalsIgnoreCase("realme")) {
                    clean = "realme";
                } else if (clean.equalsIgnoreCase("motorola") || clean.equalsIgnoreCase("moto")) {
                    clean = "Motorola";
                } else if (clean.equalsIgnoreCase("nokia")) {
                    clean = "Nokia";
                } else if (clean.equalsIgnoreCase("tecno")) {
                    clean = "Tecno";
                } else if (clean.equalsIgnoreCase("nubia")) {
                    clean = "Nubia";
                } else if (clean.equalsIgnoreCase("nothing")) {
                    clean = "Nothing";
                } else if (clean.equalsIgnoreCase("masstel")) {
                    clean = "Masstel";
                } else if (clean.equalsIgnoreCase("singpc")) {
                    clean = "SingPC";
                }
                if (!normalized.contains(clean)) {
                    normalized.add(clean);
                }
            }
            if (!normalized.isEmpty()) {
                String finalBrand = String.join(",", normalized);
                criteria.setBrand(finalBrand);
                log.info("Normalized brand: '{}'", finalBrand);
            }
        }
    }

    private void normalizeTarget(ExtractedCriteria criteria) {
        if (criteria.getTarget() != null) {
            String target = criteria.getTarget().trim().toLowerCase();
            criteria.setTarget(target.isBlank() ? null : target);
        }
    }
}
