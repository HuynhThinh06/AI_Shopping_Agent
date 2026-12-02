package com.shoppingagent.shared.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

/**
 * Trích xuất địa chỉ IP thật của client một cách an toàn.
 * Chỉ tin cậy header X-Forwarded-For / X-Real-IP khi cấu hình cho phép
 * VÀ kết nối trực tiếp xuất phát từ một Reverse Proxy tin cậy, ngăn chặn
 * tấn công giả mạo IP (IP Spoofing) để vượt qua Rate Limiter hoặc làm sai lệch Audit Log.
 */
@Component
public class ClientIpResolver {

    @Value("${security.trust-forwarded-headers:false}")
    private boolean trustForwardedHeaders;

    @Value("${security.trusted-proxies:127.0.0.1,::1,0:0:0:0:0:0:0:1}")
    private List<String> trustedProxies;

    public String resolveCurrentClientIp() {
        try {
            var attributes = RequestContextHolder.getRequestAttributes();
            if (attributes instanceof ServletRequestAttributes sra) {
                return resolveClientIp(sra.getRequest());
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "127.0.0.1";
        }
        String remoteAddr = normalizeIp(request.getRemoteAddr());
        if (remoteAddr == null) {
            remoteAddr = "127.0.0.1";
        }

        if (trustForwardedHeaders && isTrustedProxy(remoteAddr)) {
            String vercelXff = request.getHeader("X-Vercel-Forwarded-For");
            if (vercelXff != null && !vercelXff.isBlank()) {
                for (String part : vercelXff.split(",")) {
                    String candidate = normalizeIp(part);
                    if (candidate != null && !isTrustedProxy(candidate)) {
                        return truncateIp(candidate);
                    }
                }
            }

            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String[] parts = xff.split(",");
                // Duyệt từ phải sang trái để lấy IP gần nhất không thuộc dải proxy tin cậy
                for (int i = parts.length - 1; i >= 0; i--) {
                    String candidate = normalizeIp(parts[i]);
                    if (candidate != null && !isTrustedProxy(candidate)) {
                        return truncateIp(candidate);
                    }
                }
                // Nếu toàn bộ chuỗi là trusted proxy, lấy phần tử đầu tiên
                String first = normalizeIp(parts[0]);
                if (first != null) {
                    return truncateIp(first);
                }
            }

            String xRealIp = normalizeIp(request.getHeader("X-Real-IP"));
            if (xRealIp != null) {
                return truncateIp(xRealIp);
            }
        }

        return truncateIp(remoteAddr);
    }

    private boolean isTrustedProxy(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        if (trustedProxies != null) {
            for (String proxy : trustedProxies) {
                if (proxy != null && proxy.trim().equalsIgnoreCase(ip)) {
                    return true;
                }
            }
        }
        return isLoopbackOrPrivateIp(ip);
    }

    private boolean isLoopbackOrPrivateIp(String ip) {
        if ("127.0.0.1".equals(ip) || "::1".equals(ip) || "0:0:0:0:0:0:0:1".equals(ip)) {
            return true;
        }
        if (ip.startsWith("10.") || ip.startsWith("192.168.")) {
            return true;
        }
        if (ip.startsWith("172.")) {
            String[] octets = ip.split("\\.");
            if (octets.length >= 2) {
                try {
                    int second = Integer.parseInt(octets[1]);
                    return second >= 16 && second <= 31;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return false;
    }

    private String normalizeIp(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "unknown".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private String truncateIp(String ip) {
        return ip.length() > 45 ? ip.substring(0, 45) : ip;
    }
}
