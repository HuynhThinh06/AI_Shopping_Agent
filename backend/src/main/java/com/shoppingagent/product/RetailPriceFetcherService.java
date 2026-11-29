package com.shoppingagent.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Fetches and parses live promotional and original list prices from whitelisted retail URLs.
 */
@Slf4j
@Service
public class RetailPriceFetcherService {

    public record FetchedRetailPrice(Long price, Long originalPrice, String note) {}

    private static final Set<String> ALLOWED_DOMAINS = Set.of(
            "thegioididong.com",
            "dienmayxanh.com",
            "topzone.vn"
    );

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern LD_JSON_PATTERN = Pattern.compile(
            "<script[^>]*type=[\"']application/ld\\+json[\"'][^>]*>(.*?)</script>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern DEL_TAG_PATTERN = Pattern.compile(
            "<del[^>]*>(.*?)</del>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern PRESENT_SPAN_PATTERN = Pattern.compile(
            "<span[^>]*text-red-5[^>]*>(.*?)</span>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern LEGACY_PRESENT_PATTERN = Pattern.compile(
            "class=[\"'][^\"']*box-price-present[^\"']*[\"'][^>]*>(.*?)</",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern LEGACY_OLD_PATTERN = Pattern.compile(
            "class=[\"'][^\"']*(?:box-price-old|old-price)[^\"']*[\"'][^>]*>(.*?)</",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern CODE_PARAM_PATTERN = Pattern.compile("[?&]code=([^&#]+)");
    private static final Pattern HTML_COMMENT_OR_TAG = Pattern.compile("<!--.*?-->|<[^>]+>", Pattern.DOTALL);

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final int timeoutSeconds;

    @Autowired
    public RetailPriceFetcherService(
            @Autowired(required = false) ObjectMapper objectMapper,
            @Value("${price.sync.timeout-seconds:15}") int timeoutSeconds) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.timeoutSeconds = Math.min(Math.max(timeoutSeconds, 5), 60);
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(Math.min(10, this.timeoutSeconds)))
                .build();
    }

    public RetailPriceFetcherService() {
        this(new ObjectMapper(), 15);
    }

    public static boolean isAllowedRetailUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) {
                return false;
            }
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            for (String allowed : ALLOWED_DOMAINS) {
                if (lowerHost.equals(allowed) || lowerHost.endsWith("." + allowed)) {
                    return true;
                }
            }
            return false;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public Optional<FetchedRetailPrice> fetchPrice(String productUrl) {
        if (!isAllowedRetailUrl(productUrl)) {
            return Optional.empty();
        }
        try {
            URI uri = URI.create(productUrl.trim());
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
                    .header("Accept-Encoding", "gzip")
                    .build();

            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                log.debug("[RetailPriceFetcher] Non-2xx status={} for url={}", status, productUrl);
                try (InputStream ignored = response.body()) {
                    // close stream cleanly
                }
                return Optional.empty();
            }

            String encoding = response.headers().firstValue("Content-Encoding").orElse("");
            String html = readBody(response.body(), encoding);
            return extractPriceFromHtml(html, productUrl);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception ex) {
            log.debug("[RetailPriceFetcher] Failed to fetch url={}: {}", productUrl, ex.getMessage());
            return Optional.empty();
        }
    }

    public Optional<FetchedRetailPrice> extractPriceFromHtml(String html, String sourceUrl) {
        if (html == null || html.isBlank()) {
            return Optional.empty();
        }

        Long currentPrice = extractPriceFromJsonLd(html, sourceUrl);
        if (currentPrice == null) {
            currentPrice = extractFirstValidPrice(PRESENT_SPAN_PATTERN, html);
        }
        if (currentPrice == null) {
            currentPrice = extractFirstValidPrice(LEGACY_PRESENT_PATTERN, html);
        }
        if (currentPrice == null || currentPrice < 1000L) {
            return Optional.empty();
        }

        Long originalPrice = extractOriginalPriceFromDel(html, currentPrice);
        if (originalPrice == null) {
            Long legacyOld = extractFirstValidPrice(LEGACY_OLD_PATTERN, html);
            if (legacyOld != null && legacyOld > currentPrice && legacyOld <= Math.round(currentPrice * 2.5)) {
                originalPrice = legacyOld;
            }
        }

        Long normalizedOriginal = PriceHistoryService.normalizeOriginalPrice(currentPrice, originalPrice);
        Integer discountPct = PriceHistoryService.computeDiscountPercent(currentPrice, normalizedOriginal);
        String host = extractHostLabel(sourceUrl);
        String note = discountPct != null
                ? String.format("Đồng bộ tự động (%s, giảm %d%%)", host, discountPct)
                : String.format("Đồng bộ tự động (%s)", host);

        return Optional.of(new FetchedRetailPrice(currentPrice, normalizedOriginal, note));
    }

    private Long extractPriceFromJsonLd(String html, String sourceUrl) {
        String targetCode = extractCodeParam(sourceUrl);
        Matcher matcher = LD_JSON_PATTERN.matcher(html);
        while (matcher.find()) {
            String rawJson = matcher.group(1);
            if (rawJson == null || rawJson.isBlank()) {
                continue;
            }
            try {
                Object parsed = objectMapper.readValue(rawJson.trim(), Object.class);
                Long found = findOfferPriceInJsonLd(parsed, targetCode);
                if (found != null && found >= 1000L) {
                    return found;
                }
            } catch (Exception ignored) {
                // malformed JSON-LD block; continue checking remaining scripts
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Long findOfferPriceInJsonLd(Object node, String targetCode) {
        if (node instanceof List<?> list) {
            for (Object item : list) {
                Long price = findOfferPriceInJsonLd(item, targetCode);
                if (price != null) {
                    return price;
                }
            }
            return null;
        }
        if (!(node instanceof Map<?, ?> rawMap)) {
            return null;
        }
        Map<String, Object> map = (Map<String, Object>) rawMap;
        Object typeObj = map.get("@type");
        String type = typeObj != null ? String.valueOf(typeObj) : "";

        if ("ProductGroup".equalsIgnoreCase(type)) {
            Object variantsObj = map.get("hasVariant");
            if (variantsObj instanceof List<?> variants && !variants.isEmpty()) {
                Long fallbackPrice = null;
                for (Object vObj : variants) {
                    if (!(vObj instanceof Map<?, ?> vMapRaw)) continue;
                    Map<String, Object> vMap = (Map<String, Object>) vMapRaw;
                    Long vPrice = extractOfferPrice(vMap.get("offers"));
                    if (vPrice == null || vPrice < 1000L) continue;

                    if (targetCode != null && matchesVariantCode(vMap, targetCode)) {
                        return vPrice;
                    }
                    boolean inStock = isOfferInStock(vMap.get("offers"));
                    if (inStock && fallbackPrice == null) {
                        fallbackPrice = vPrice;
                    } else if (fallbackPrice == null) {
                        fallbackPrice = vPrice;
                    }
                }
                if (fallbackPrice != null) {
                    return fallbackPrice;
                }
            }
        }

        if ("Product".equalsIgnoreCase(type) && map.containsKey("offers")) {
            Long price = extractOfferPrice(map.get("offers"));
            if (price != null && price >= 1000L) {
                return price;
            }
        }

        if (map.containsKey("@graph")) {
            return findOfferPriceInJsonLd(map.get("@graph"), targetCode);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private boolean matchesVariantCode(Map<String, Object> variant, String targetCode) {
        String sku = variant.get("sku") != null ? String.valueOf(variant.get("sku")) : "";
        String id = variant.get("@id") != null ? String.valueOf(variant.get("@id")) : "";
        Object offersObj = variant.get("offers");
        String offerUrl = "";
        if (offersObj instanceof Map<?, ?> offerMap) {
            Object u = ((Map<String, Object>) offerMap).get("url");
            offerUrl = u != null ? String.valueOf(u) : "";
        }
        return sku.equalsIgnoreCase(targetCode) || id.contains(targetCode) || offerUrl.contains(targetCode);
    }

    @SuppressWarnings("unchecked")
    private boolean isOfferInStock(Object offersObj) {
        Map<String, Object> offer = resolvePrimaryOfferMap(offersObj);
        if (offer == null) return false;
        Object avail = offer.get("availability");
        return avail != null && String.valueOf(avail).toLowerCase(Locale.ROOT).contains("instock");
    }

    private Long extractOfferPrice(Object offersObj) {
        Map<String, Object> offer = resolvePrimaryOfferMap(offersObj);
        if (offer == null) {
            return null;
        }
        Object priceVal = offer.get("price");
        if (priceVal == null) {
            priceVal = offer.get("lowPrice");
        }
        if (priceVal instanceof Number num) {
            long val = Math.round(num.doubleValue());
            return val >= 1000L ? val : null;
        }
        return priceVal != null ? parseVndDigits(String.valueOf(priceVal)) : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resolvePrimaryOfferMap(Object offersObj) {
        if (offersObj instanceof List<?> list && !list.isEmpty()) {
            Object first = list.get(0);
            return first instanceof Map<?, ?> ? (Map<String, Object>) first : null;
        }
        if (offersObj instanceof Map<?, ?>) {
            return (Map<String, Object>) offersObj;
        }
        return null;
    }

    private Long extractOriginalPriceFromDel(String html, long currentPrice) {
        long maxReasonable = Math.round(currentPrice * 2.5);
        Matcher matcher = DEL_TAG_PATTERN.matcher(html);
        while (matcher.find()) {
            String inner = stripTagsAndComments(matcher.group(1));
            Long candidate = parseVndDigits(inner);
            if (candidate != null && candidate > currentPrice && candidate <= maxReasonable) {
                return candidate;
            }
        }
        return null;
    }

    private Long extractFirstValidPrice(Pattern pattern, String html) {
        Matcher matcher = pattern.matcher(html);
        while (matcher.find()) {
            String inner = stripTagsAndComments(matcher.group(1));
            Long candidate = parseVndDigits(inner);
            if (candidate != null && candidate >= 1000L) {
                return candidate;
            }
        }
        return null;
    }

    static Long parseVndDigits(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String digits = raw.replaceAll("[^\\d]", "");
        if (digits.isEmpty() || digits.length() > 11) {
            return null;
        }
        try {
            long val = Long.parseLong(digits);
            return val >= 1000L ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String stripTagsAndComments(String raw) {
        if (raw == null) return "";
        return HTML_COMMENT_OR_TAG.matcher(raw).replaceAll("").trim();
    }

    private static String extractCodeParam(String sourceUrl) {
        if (sourceUrl == null) return null;
        Matcher m = CODE_PARAM_PATTERN.matcher(sourceUrl);
        return m.find() ? m.group(1) : null;
    }

    private static String extractHostLabel(String sourceUrl) {
        if (sourceUrl == null) return "nguồn bán lẻ";
        try {
            String host = URI.create(sourceUrl.trim()).getHost();
            return host != null ? host.replaceFirst("^www\\.", "") : "nguồn bán lẻ";
        } catch (Exception ex) {
            return "nguồn bán lẻ";
        }
    }

    private static String readBody(InputStream rawStream, String contentEncoding) throws IOException {
        try (InputStream in = contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip")
                ? new GZIPInputStream(rawStream)
                : rawStream;
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int len;
            int total = 0;
            int maxBytes = 4 * 1024 * 1024;
            while ((len = in.read(buffer)) != -1) {
                total += len;
                if (total > maxBytes) {
                    out.write(buffer, 0, len - (total - maxBytes));
                    break;
                }
                out.write(buffer, 0, len);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }
}
