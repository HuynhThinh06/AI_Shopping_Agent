package com.shoppingagent.search;

import com.shoppingagent.search.dto.ExtractedCriteria;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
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
                    + "bền|bền bỉ|uy tín|review tốt|đánh giá cao|đánh giá tốt|ưu tiên đánh giá|chất lượng tốt nhất"
                    + ")(?![\\p{L}\\p{N}])",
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
        normalizeSpecs(criteria);
        normalizeTarget(criteria);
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

    private static final java.util.Set<String> NUMERIC_SPEC_KEYS = java.util.Set.of(
            "ram", "storage", "battery", "weight", "screen_size", "refresh_rate"
    );

    private void normalizeSpecs(ExtractedCriteria criteria) {
        if (criteria.getRequiredSpecs() == null) {
            criteria.setRequiredSpecs(new HashMap<>());
            return;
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

                // Xóa các đơn vị bị dính vào do LLM sinh ra, ví dụ: "16GB" -> "16", "120Hz" -> "120"
                String cleanVal = trimmedVal.replaceAll("(?i)\\s*(GB|TB|mAh|Wh|inch|Hz|kg)$", "").trim();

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
            "(?:mac\\s*book|mac\\s+m\\d*|apple|iphone|vivobook|zenbook|asus|rog|thinkpad|ideapad|legion|lenovo|inspiron|vostro|xps|dell|pavilion|envy|spectre|hp|aspire|predator|nitro|acer|msi|galaxy|samsung|redmi|xiaomi|oppo|vivo|realme|mac)";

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
        String categoryCode = criteria.getCategoryCode();
        Map<String, String> excludedDedup = new LinkedHashMap<>();

        // 1. Thu thập excludedBrands do LLM trích xuất
        if (criteria.getExcludedBrands() != null) {
            for (String rawExcluded : criteria.getExcludedBrands()) {
                String canonical = canonicalizeBrand(rawExcluded, categoryCode);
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
                    String canonical = canonicalizeBrand(tokenMatcher.group(1), categoryCode);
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

        // 3. Chuẩn hóa brand mong muốn và xóa nếu bị trùng với excludedBrands
        String b = canonicalizeBrand(criteria.getBrand(), categoryCode);
        if (b != null && isBrandExcluded(b, normalizedExcluded)) {
            log.warn("Cleared brand '{}' because it conflicts with excludedBrands {}", b, normalizedExcluded);
            b = null;
        }

        // 4. Fallback trích xuất thương hiệu CHỈ trên phần positiveQuery (đã loại bỏ các cụm phủ định)
        if ((b == null || b.isBlank()) && !positiveQuery.isBlank()) {
            Matcher positiveMatcher = BRAND_TOKEN_PATTERN.matcher(positiveQuery);
            while (positiveMatcher.find()) {
                String candidateBrand = canonicalizeBrand(positiveMatcher.group(1), categoryCode);
                if (candidateBrand != null && !isBrandExcluded(candidateBrand, normalizedExcluded)) {
                    b = candidateBrand;
                    break;
                }
            }
        }

        criteria.setBrand(b);
        if (b != null) {
            log.info("Normalized brand: '{}'", b);
        }
        if (!normalizedExcluded.isEmpty()) {
            log.info("Normalized excludedBrands: {}", normalizedExcluded);
        }
    }

    private String canonicalizeBrand(String raw, String categoryCode) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim().replaceAll("\\s+", " ");
        String lower = clean.toLowerCase();

        if (lower.equals("apple") || lower.equals("mac") || lower.equals("macbook")
                || lower.equals("mac book") || lower.matches("mac\\s+m\\d*")) {
            if ("phone".equalsIgnoreCase(categoryCode)) {
                return "iPhone";
            }
            if ("laptop".equalsIgnoreCase(categoryCode) || !lower.equals("apple")) {
                return "MacBook";
            }
            return "Apple";
        }
        if (lower.equals("iphone")) {
            return "iPhone";
        }
        if (lower.equals("asus") || lower.equals("vivobook") || lower.equals("zenbook") || lower.equals("rog")) {
            return "Asus";
        }
        if (lower.equals("dell") || lower.equals("inspiron") || lower.equals("vostro") || lower.equals("xps")) {
            return "Dell";
        }
        if (lower.equals("hp") || lower.equals("pavilion") || lower.equals("envy") || lower.equals("spectre")) {
            return "HP";
        }
        if (lower.equals("lenovo") || lower.equals("thinkpad") || lower.equals("ideapad") || lower.equals("legion")) {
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
        if (lower.equals("xiaomi") || lower.equals("redmi")) {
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

    private void normalizeTarget(ExtractedCriteria criteria) {
        if (criteria.getTarget() != null) {
            String target = criteria.getTarget().trim().toLowerCase();
            criteria.setTarget(target.isBlank() ? null : target);
        }
    }
}
