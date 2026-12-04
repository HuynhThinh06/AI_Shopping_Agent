package com.shoppingagent.search;

import com.shoppingagent.search.dto.ExtractedCriteria;
import com.shoppingagent.shared.entity.Product;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tiện ích phân loại thiết bị (smartphone vs điện thoại phổ thông / "cục gạch")
 * và đọc thông số kỹ thuật an toàn từ JSONB specs.
 */
final class DeviceClassificationHelper {

    private static final Pattern FIRST_NUMBER_PATTERN = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)");

    private static final Pattern FEATURE_PHONE_NAME_PATTERN = Pattern.compile(
            "(?:cục gạch|phổ thông|phím bấm|\\bizi\\b|\\bfami\\b|nokia\\s+(?:105|106|110|215|220|235|3210)|hmd\\s+105)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final List<String> FEATURE_OS_KEYWORDS = List.of(
            "series 30", "s30+", "kaios", "mocor", "rtos", "symbian", "feature"
    );

    private static final List<String> SMARTPHONE_OS_KEYWORDS = List.of(
            "android", "ios", "hyperos", "originos", "coloros", "one ui",
            "magicos", "nothing os", "harmonyos", "miui", "oxygenos", "funtouch", "realme ui"
    );

    private static final List<String> PHONE_NAME_KEYWORDS = List.of(
            "điện thoại", "iphone", "galaxy", "redmi", "xiaomi", "oppo", "vivo",
            "realme", "honor", "motorola", "nokia", "masstel", "tecno", "nubia", "nothing phone"
    );

    private static final Set<String> FEATURE_PHONE_TARGETS = Set.of("basic", "feature_phone");

    private static final List<String> FEATURE_PHONE_QUERY_KEYWORDS = List.of(
            "cục gạch", "phím bấm", "bàn phím", "điện thoại phổ thông", "máy phổ thông",
            "chỉ nghe gọi", "nghe gọi cơ bản", "máy phụ nghe gọi", "feature phone",
            "masstel", "izi ", "fami ", "nokia 105", "nokia 106", "nokia 110",
            "nokia 215", "nokia 220", "nokia 235", "nokia 3210"
    );

    private static final List<String> SMARTPHONE_APP_SIGNALS = List.of(
            "zalo", "youtube", "facebook", "tiktok", "instagram", "đọc báo",
            "lướt web", "xem phim", "video", "gọi video", "smartphone",
            "cảm ứng", "android", "ios", "chụp ảnh", "màn hình to",
            "màn hình lớn", "màn to"
    );

    private static final Pattern PHONE_5G_PATTERN = Pattern.compile(
            "(?<![a-z0-9])5g(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern IPHONE_5G_SERIES_PATTERN = Pattern.compile(
            "iphone\\s*(?:1[2-9]|air)",
            Pattern.CASE_INSENSITIVE
    );

    private DeviceClassificationHelper() {
    }

    static boolean isPhoneProduct(Product product, ExtractedCriteria criteria) {
        if (criteria != null && criteria.getCategoryCode() != null && !criteria.getCategoryCode().isBlank()) {
            return "phone".equalsIgnoreCase(criteria.getCategoryCode().trim());
        }
        if (product != null && product.getCategory() != null && product.getCategory().getCode() != null) {
            return "phone".equalsIgnoreCase(product.getCategory().getCode().trim());
        }
        if (product == null) {
            return false;
        }

        Map<String, Object> specs = product.getSpecs();
        String nameLower = product.getName() != null ? product.getName().toLowerCase(Locale.ROOT) : "";

        boolean hasVga = hasSpecKey(specs, "vga");
        boolean hasCpu = hasSpecKey(specs, "cpu");
        boolean hasChipset = hasSpecKey(specs, "chipset");

        if (hasVga || (hasCpu && !hasChipset) || nameLower.contains("laptop") || nameLower.contains("macbook")) {
            return false;
        }
        if (hasChipset || hasSpecKey(specs, "camera") || hasSpecKey(specs, "front_camera") || hasSpecKey(specs, "charging")) {
            return true;
        }
        for (String kw : PHONE_NAME_KEYWORDS) {
            if (nameLower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    static boolean isFeaturePhone(Product product) {
        if (product == null) {
            return false;
        }

        Map<String, Object> specs = product.getSpecs();
        if (hasSpecKey(specs, "vga") || (hasSpecKey(specs, "cpu") && !hasSpecKey(specs, "chipset"))) {
            return false;
        }

        String os = getStringSpec(specs, "os").toLowerCase(Locale.ROOT);
        if (!os.isEmpty()) {
            for (String kw : FEATURE_OS_KEYWORDS) {
                if (os.contains(kw)) {
                    return true;
                }
            }
            for (String kw : SMARTPHONE_OS_KEYWORDS) {
                if (os.contains(kw)) {
                    return false;
                }
            }
        }

        Double screenSize = parseDoubleSpec(specs, "screen_size");
        if (screenSize != null && screenSize > 0 && screenSize < 4.5) {
            return true;
        }

        boolean lacksSmartphoneCore = parseDoubleSpec(specs, "ram") == null
                && parseDoubleSpec(specs, "storage") == null
                && parseDoubleSpec(specs, "camera") == null;

        if (lacksSmartphoneCore) {
            Double battery = parseDoubleSpec(specs, "battery");
            if (battery != null && battery > 0 && battery < 2500.0) {
                return true;
            }
            String brand = product.getBrand() != null ? product.getBrand().trim().toLowerCase(Locale.ROOT) : "";
            String name = product.getName() != null ? product.getName().trim().toLowerCase(Locale.ROOT) : "";
            if ("masstel".equals(brand) || FEATURE_PHONE_NAME_PATTERN.matcher(name).find()) {
                return true;
            }
            if (product.getPrice() != null && product.getPrice() > 0 && product.getPrice() < 1_800_000L) {
                return true;
            }
        }

        return false;
    }

    static boolean wantsFeaturePhone(String queryText, ExtractedCriteria criteria) {
        if (criteria != null) {
            if (criteria.getBudgetMax() != null && criteria.getBudgetMax() <= 2_000_000L) {
                return true;
            }
            if (criteria.getTarget() != null
                    && FEATURE_PHONE_TARGETS.contains(criteria.getTarget().trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
            if (criteria.getBrand() != null && criteria.getBrand().toLowerCase(Locale.ROOT).contains("masstel")) {
                return true;
            }
        }

        if (queryText != null && !queryText.isBlank()) {
            String lower = queryText.toLowerCase(Locale.ROOT);
            boolean explicitLiteral = lower.contains("cục gạch") || lower.contains("phím bấm") || lower.contains("masstel");
            boolean hasAppSignals = hasSmartphoneAppSignals(queryText);
            for (String kw : FEATURE_PHONE_QUERY_KEYWORDS) {
                if (lower.contains(kw)) {
                    if (!hasAppSignals || explicitLiteral) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static boolean hasSmartphoneAppSignals(String queryText) {
        if (queryText == null || queryText.isBlank()) {
            return false;
        }
        String lower = queryText.toLowerCase(Locale.ROOT);
        for (String kw : SMARTPHONE_APP_SIGNALS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    static boolean is5GPhone(Product product) {
        if (product == null) {
            return false;
        }
        String name = product.getName() != null ? product.getName().toLowerCase(Locale.ROOT) : "";
        if (PHONE_5G_PATTERN.matcher(name).find() || IPHONE_5G_SERIES_PATTERN.matcher(name).find()) {
            return true;
        }
        String networkInfo = getStringSpec(product.getSpecs(), "network", "chipset", "sim").toLowerCase(Locale.ROOT);
        return !networkInfo.isEmpty() && PHONE_5G_PATTERN.matcher(networkInfo).find();
    }

    static String getStringSpec(Map<String, Object> specs, String... keys) {
        Object raw = getSpecObject(specs, keys);
        return raw != null ? raw.toString().trim() : "";
    }

    static Double parseDoubleSpec(Map<String, Object> specs, String... keys) {
        Object raw = getSpecObject(specs, keys);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number num) {
            double val = num.doubleValue();
            return Double.isNaN(val) ? null : val;
        }
        return parseFirstDouble(raw.toString());
    }

    static Double parseFirstDouble(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return null;
        }
        String normalized = rawText.trim().replace(',', '.');
        Matcher matcher = FIRST_NUMBER_PATTERN.matcher(normalized);
        if (matcher.find()) {
            try {
                return Double.parseDouble(matcher.group(1));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    static boolean hasSpecKey(Map<String, Object> specs, String... keys) {
        return getSpecObject(specs, keys) != null;
    }

    static Object getSpecObject(Map<String, Object> specs, String... keys) {
        if (specs == null || specs.isEmpty() || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (key == null) continue;
            if (specs.containsKey(key)) {
                Object val = specs.get(key);
                if (val != null) return val;
            }
            for (Map.Entry<String, Object> entry : specs.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }
}
