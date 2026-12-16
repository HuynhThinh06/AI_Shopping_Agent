package com.shoppingagent.review;

import com.shoppingagent.shared.entity.Review;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Lọc bỏ review rác trước khi đưa vào LLM để tóm tắt.
 *
 * 7 tiêu chí lọc (theo thứ tự ưu tiên):
 *  1. null hoặc blank
 *  2. Quá ngắn (< 10 ký tự)
 *  3. Chỉ chứa emoji / ký tự đặc biệt (không có chữ cái hay số)
 *  4. Lặp ký tự bất thường ("aaaaaaa", "!!!!!!")
 *  5. Chứa URL hoặc số điện thoại (spam quảng cáo)
 *  6. Toàn chữ in HOA (> 70% ký tự là uppercase) — thường là spam
 *  7. Chứa ≥ 2 từ khoá giao hàng/vận chuyển (không phản ánh chất lượng sản phẩm)
 *  8. Trùng nội dung hoàn toàn với review khác (dedup)
 */
@Slf4j
@Service
public class ReviewFilterService {

    private static final int    MIN_LENGTH       = 10;
    private static final double MAX_REPEAT_RATIO = 0.7;
    private static final double MAX_UPPERCASE_RATIO = 0.70;

    /**
     * Bắt URL (http/https/www) và số điện thoại Việt Nam (10-11 chữ số liên tiếp).
     * Lookahead/lookbehind để không bắt nhầm số trong câu ("giảm 10 lần").
     */
    private static final Pattern URL_OR_PHONE_PATTERN = Pattern.compile(
            "(https?://|www\\.|(?<!\\d)\\d{10,11}(?!\\d))",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern XSS_HTML_PATTERN = Pattern.compile(
            "<\\s*/?\\s*(script|img|svg|iframe|object|embed|style|link)\\b|on(error|load|click|mouseover)\\s*=|javascript:",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Từ khoá phản ánh trải nghiệm vận chuyển / shop — KHÔNG liên quan sản phẩm.
     * Nếu review chứa >= 2 từ khoá này → khả năng cao là spam giao hàng, loại bỏ.
     */
    private static final Pattern DIACRITICS_PATTERN =
            Pattern.compile("\\p{InCombiningDiacriticalMarks}+");

    private static final List<String> DELIVERY_SPAM_KEYWORDS = List.of(
            "giao hang nhanh", "dong goi can than", "shop uy tin",
            "se quay lai", "mua lan", "ung ho shop", "ship nhanh",
            "dong hang chac", "freeship", "giao dung hen", "nhan hang nhanh",
            "dong goi dep", "nhiet tinh", "tu van nhiet tinh"
    );

    // ────────────────────────────────────────────────────────────────────────────

    public List<String> filter(List<Review> reviews) {
        long total = reviews.size();
        List<String> filtered = reviews.stream()
                .map(Review::getContent)
                .filter(this::isValid)
                .map(this::removeEmojis)
                .map(String::trim)
                .filter(c -> c.length() >= MIN_LENGTH) // Kiểm tra lại sau khi xóa emoji
                .distinct()     // loại trùng nội dung hoàn toàn
                .toList();

        log.info("[ReviewFilter] {}/{} reviews passed filter ({} removed)",
                filtered.size(), total, total - filtered.size());
        return filtered;
    }

    // ── Public & Private helpers ─────────────────────────────────────────────────────────

    public String removeEmojis(String text) {
        if (text == null) return null;
        return text.replaceAll("[^\\p{L}\\p{N}\\p{P}\\p{Z}\\p{Sc}\\p{Sm}]", "");
    }

    public boolean isValid(String content) {
        if (content == null) return false;
        String trimmed = content.trim();

        // Tiêu chí 2: Quá ngắn
        if (trimmed.length() < MIN_LENGTH) return false;

        // Tiêu chí 3: Chỉ emoji / ký tự đặc biệt, không có chữ hay số
        if (!trimmed.matches(".*[\\p{L}\\d].*")) return false;

        // Tiêu chí 4: Lặp ký tự bất thường ("aaaaaaa", "!!!!!!")
        if (hasExcessiveRepeat(trimmed)) return false;

        // Tiêu chí 5: Chứa URL, số điện thoại hoặc mã HTML/XSS nguy hiểm
        if (URL_OR_PHONE_PATTERN.matcher(trimmed).find() || XSS_HTML_PATTERN.matcher(trimmed).find()) {
            log.debug("[ReviewFilter] Lọc spam URL/phone/XSS: '{}'",
                    trimmed.substring(0, Math.min(60, trimmed.length())));
            return false;
        }

        // Tiêu chí 6: Toàn chữ in HOA (spam kiểu "SẢN PHẨM RẤT TỐT !!!!")
        if (isAllCaps(trimmed)) return false;

        // Tiêu chí 7: Quá nhiều từ khoá giao hàng (không nói về sản phẩm)
        if (isDeliverySpam(trimmed)) {
            log.debug("[ReviewFilter] Lọc spam giao hàng: '{}'",
                    trimmed.substring(0, Math.min(60, trimmed.length())));
            return false;
        }

        return true;
    }

    /** TRUE nếu bất kỳ ký tự nào (bỏ khoảng trắng) chiếm > MAX_REPEAT_RATIO hoặc lặp liên tiếp >= 6 lần */
    private boolean hasExcessiveRepeat(String text) {
        String compact = text.replaceAll("\\s+", "");
        if (compact.length() < 4) return false;
        java.util.Map<Integer, Long> freq = new java.util.HashMap<>();
        int maxConsecutive = 1;
        int currentConsecutive = 1;
        int prevChar = -1;
        for (int i = 0; i < compact.length(); ) {
            int cp = compact.codePointAt(i);
            int normCp = Character.toLowerCase(cp);
            freq.merge(normCp, 1L, Long::sum);
            if (normCp == prevChar) {
                currentConsecutive++;
                if (currentConsecutive > maxConsecutive) {
                    maxConsecutive = currentConsecutive;
                }
            } else {
                currentConsecutive = 1;
                prevChar = normCp;
            }
            i += Character.charCount(cp);
        }
        if (maxConsecutive >= 6) {
            return true;
        }
        long maxCount = freq.values().stream().mapToLong(Long::longValue).max().orElse(0L);
        return (double) maxCount / compact.length() > MAX_REPEAT_RATIO;
    }

    /** TRUE nếu > 70% chữ cái trong text là chữ HOA (tính trên tập chữ cái) */
    private boolean isAllCaps(String text) {
        long letters = text.chars().filter(Character::isLetter).count();
        if (letters < 6) return false;  // quá ít chữ → không đủ để kết luận
        long upperCase = text.chars().filter(Character::isUpperCase).count();
        return (double) upperCase / letters > MAX_UPPERCASE_RATIO;
    }

    /**
     * TRUE nếu review chứa >= 2 từ khoá giao hàng.
     * Một review nói về vận chuyển đơn thuần không phản ánh chất lượng sản phẩm
     * nên không nên đưa vào LLM để tóm tắt ưu/nhược điểm sản phẩm.
     */
    private String normalizeVietnamese(String text) {
        if (text == null) {
            return "";
        }
        String decomposed = java.text.Normalizer.normalize(
                text.toLowerCase(java.util.Locale.ROOT),
                java.text.Normalizer.Form.NFD
        );
        return DIACRITICS_PATTERN.matcher(decomposed)
                .replaceAll("")
                .replace('\u0111', 'd')
                .replaceAll("\\s+", " ")
                .trim();
    }

    private boolean isDeliverySpam(String text) {
        String normalized = normalizeVietnamese(text);
        long matches = DELIVERY_SPAM_KEYWORDS.stream()
                .filter(normalized::contains)
                .count();
        return matches >= 2;
    }
}
