package com.shoppingagent.shared.security;

import java.net.URI;

/**
 * Kiểm tra an toàn URL nhằm ngăn chặn tấn công Stored XSS (javascript:, data:, vbscript:...).
 */
public final class UrlValidator {

    private UrlValidator() {
    }

    public static boolean isValidHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        String trimmed = rawUrl.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) {
                return false;
            }
            return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static void validateOptionalHttpUrl(String rawUrl, String fieldName) {
        if (rawUrl != null && !rawUrl.isBlank() && !isValidHttpUrl(rawUrl)) {
            throw new IllegalArgumentException(
                    "Đường dẫn '" + fieldName + "' không hợp lệ. Chỉ chấp nhận URL bắt đầu bằng http:// hoặc https://");
        }
    }
}
