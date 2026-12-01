package com.shoppingagent.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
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

    public record FetchedRetailPrice(Long price, Long originalPrice, String note, boolean inStock) {
        public FetchedRetailPrice(Long price, Long originalPrice, String note) {
            this(price, originalPrice, note, true);
        }
    }

    public record RetailerInfo(String code, String name) {}

    public record FetchAttempt(
            FetchedRetailPrice data,
            String errorReason,
            boolean networkLevelError,
            boolean discontinued
    ) {
        public FetchAttempt(FetchedRetailPrice data, String errorReason, boolean networkLevelError) {
            this(data, errorReason, networkLevelError, false);
        }

        public boolean isSuccess() {
            return data != null;
        }
    }

    private static final Set<String> ALLOWED_DOMAINS = Set.of(
            "thegioididong.com",
            "dienmayxanh.com",
            "topzone.vn",
            "cellphones.com.vn",
            "fptshop.com.vn"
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
            "class=[\"'][^\"']*(?:box-price-old|old-price|product__price--through|line-through)[^\"']*[\"'][^>]*>(.*?)</",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern JSON_ORIG_PRICE_PATTERN = Pattern.compile(
            "\\\\?\"(?:originalPrice|marketPrice|oldPrice|listPrice|priceOld)\\\\?\"\\s*:\\s*(\\d{6,10})",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CODE_PARAM_PATTERN = Pattern.compile("[?&]code=([^&#]+)");
    private static final Pattern SKU_PARAM_PATTERN = Pattern.compile("[?&]sku=([^&#]+)");
    private static final Pattern PAIR_RAM_ROM_PATTERN = Pattern.compile("\\b(\\d{1,2})\\s*(?:gb)?\\s*/\\s*(\\d{2,4})\\s*(gb|tb)\\b");
    private static final Pattern STORAGE_UNIT_PATTERN = Pattern.compile("\\b(\\d+(?:\\.\\d+)?)\\s*(tb|gb)\\b");
    private static final Pattern RAM_GB_PATTERN = Pattern.compile("\\b(\\d{1,2})\\s*gb\\b");
    private static final Pattern VARIANTS_ARRAY_START_PATTERN = Pattern.compile("\"variants\"\\s*:\\s*\\[");
    private static final Pattern FPT_RSC_PRICE_BLOCK_PATTERN = Pattern.compile(
            "\"price\"\\s*:\\s*(\\d{6,10})\\s*,\\s*\"loyaltyPoint\"\\s*:\\s*\\d+\\s*,\\s*\"finalPrice\"\\s*:\\s*(\\d{6,10})\\s*,\\s*\"discount\"\\s*:\\s*(\\d+)"
    );
    private static final Set<String> FPT_SPEC_PROPS = Set.of("rom", "ram", "storage", "capacity", "version", "ramrom");
    private static final Set<String> FPT_STORAGE_PROPS = Set.of("rom", "storage", "capacity");
    private static final String NEXT_F_CHUNK_PREFIX = "self.__next_f.push([1,\"";
    private static final Pattern HTML_COMMENT_OR_TAG = Pattern.compile("<!--.*?-->|<[^>]+>", Pattern.DOTALL);
    private static final Pattern DISCONTINUED_TAG_PATTERN = Pattern.compile(
            ">\\s*(?:SẢN\\s+PHẨM\\s+)?(?:NGƯNG|NGỪNG|DỪNG|TẠM\\s+NGƯNG|TẠM\\s+NGỪNG)\\s+KINH\\s+DOANH\\s*<",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern DISCONTINUED_JSONLD_PATTERN = Pattern.compile(
            "\"availability\"\\s*:\\s*\"https?://schema\\.org/Discontinued\"",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern INSTOCK_JSONLD_PATTERN = Pattern.compile(
            "\"availability\"\\s*:\\s*\"https?://schema\\.org/InStock\"",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern OUT_OF_STOCK_JSONLD_PATTERN = Pattern.compile(
            "\"availability\"\\s*:\\s*\"https?://schema\\.org/OutOfStock\"",
            Pattern.CASE_INSENSITIVE
    );

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final int timeoutSeconds;

    @Autowired
    public RetailPriceFetcherService(
            @Autowired(required = false) ObjectMapper objectMapper,
            @Value("${price.sync.timeout-seconds:10}") int timeoutSeconds,
            @Value("${price.sync.proxy-url:}") String proxyUrl) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.timeoutSeconds = Math.min(Math.max(timeoutSeconds, 5), 60);
        this.httpClient = buildHttpClient(this.timeoutSeconds, proxyUrl);
    }

    public RetailPriceFetcherService(ObjectMapper objectMapper, int timeoutSeconds) {
        this(objectMapper, timeoutSeconds, "");
    }

    public RetailPriceFetcherService() {
        this(new ObjectMapper(), 10, "");
    }

    private HttpClient buildHttpClient(int timeoutSec, String proxyUrl) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(Math.min(6, timeoutSec)));

        if (proxyUrl != null && !proxyUrl.isBlank()) {
            try {
                URI proxyUri = URI.create(proxyUrl.trim());
                String scheme = proxyUri.getScheme();
                String host = proxyUri.getHost();
                if (scheme != null
                        && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                        && host != null && !host.isBlank()) {
                    int port = proxyUri.getPort();
                    if (port <= 0) {
                        port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
                    }
                    builder.proxy(ProxySelector.of(new InetSocketAddress(host, port)));

                    String userInfo = proxyUri.getUserInfo();
                    if (userInfo != null && !userInfo.isBlank()) {
                        int sep = userInfo.indexOf(':');
                        String proxyUser = sep >= 0 ? userInfo.substring(0, sep) : userInfo;
                        char[] proxyPass = (sep >= 0 ? userInfo.substring(sep + 1) : "").toCharArray();
                        builder.authenticator(new Authenticator() {
                            @Override
                            protected PasswordAuthentication getPasswordAuthentication() {
                                if (getRequestorType() == RequestorType.PROXY) {
                                    return new PasswordAuthentication(proxyUser, proxyPass);
                                }
                                return null;
                            }
                        });
                    }
                    log.info("[RetailPriceFetcher] Configured HTTP proxy host={}:{}", host, port);
                } else {
                    log.warn("[RetailPriceFetcher] Ignoring invalid PRICE_SYNC_PROXY_URL (expected http/https URI with valid host)");
                }
            } catch (Exception ex) {
                log.warn("[RetailPriceFetcher] Ignoring malformed PRICE_SYNC_PROXY_URL: {}", ex.getMessage());
            }
        }

        return builder.build();
    }

    public static RetailerInfo detectRetailer(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return new RetailerInfo("OTHER", "Hệ thống bán lẻ");
        }
        try {
            String host = URI.create(rawUrl.trim()).getHost();
            String lower = host != null ? host.toLowerCase(Locale.ROOT) : "";
            if (lower.contains("thegioididong.com")) {
                return new RetailerInfo("TGDD", "Thế Giới Di Động");
            }
            if (lower.contains("dienmayxanh.com")) {
                return new RetailerInfo("DMX", "Điện Máy XANH");
            }
            if (lower.contains("topzone.vn")) {
                return new RetailerInfo("TOPZONE", "TopZone");
            }
            if (lower.contains("cellphones.com.vn")) {
                return new RetailerInfo("CELLPHONES", "CellphoneS");
            }
            if (lower.contains("fptshop.com.vn")) {
                return new RetailerInfo("FPTSHOP", "FPT Shop");
            }
            String clean = lower.replaceFirst("^www\\.", "");
            return new RetailerInfo("OTHER", clean.isBlank() ? "Hệ thống bán lẻ" : clean);
        } catch (Exception ex) {
            return new RetailerInfo("OTHER", "Hệ thống bán lẻ");
        }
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

    public static boolean isDiscontinuedHtml(String html) {
        if (html == null || html.isBlank()) {
            return false;
        }
        if (DISCONTINUED_TAG_PATTERN.matcher(html).find()) {
            return true;
        }
        return DISCONTINUED_JSONLD_PATTERN.matcher(html).find()
                && !INSTOCK_JSONLD_PATTERN.matcher(html).find();
    }

    public Optional<FetchedRetailPrice> fetchPrice(String productUrl) {
        return Optional.ofNullable(fetchPriceDetailed(productUrl).data());
    }

    public FetchAttempt fetchPriceDetailed(String productUrl) {
        return fetchPriceDetailed(productUrl, null);
    }

    public FetchAttempt fetchPriceDetailed(String productUrl, String expectedVariantText) {
        if (!isAllowedRetailUrl(productUrl)) {
            return new FetchAttempt(null, "URL nguồn chưa thuộc domain hỗ trợ tự động", false);
        }
        try {
            URI uri = URI.create(productUrl.trim());
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                    .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
                    .header("Accept-Encoding", "gzip")
                    .header("Cache-Control", "no-cache")
                    .header("Upgrade-Insecure-Requests", "1")
                    .header("Sec-Fetch-Dest", "document")
                    .header("Sec-Fetch-Mode", "navigate")
                    .header("Sec-Fetch-Site", "none")
                    .header("Sec-Fetch-User", "?1")
                    .header("Sec-CH-UA", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
                    .header("Sec-CH-UA-Mobile", "?0")
                    .header("Sec-CH-UA-Platform", "\"Windows\"")
                    .build();

            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                try (InputStream ignored = response.body()) {
                    // close stream cleanly
                }
                if (status == 404 || status == 410) {
                    log.info("[RetailPriceFetcher] Discontinued/gone HTTP status={} for url={}", status, productUrl);
                    return new FetchAttempt(null,
                            "Sản phẩm không còn tồn tại trên trang nguồn (HTTP " + status + ")",
                            false,
                            true);
                }
                log.warn("[RetailPriceFetcher] Non-2xx status={} for url={}", status, productUrl);
                boolean netErr = (status == 403 || status == 429 || status >= 500);
                return new FetchAttempt(null, "HTTP " + status, netErr);
            }

            String encoding = response.headers().firstValue("Content-Encoding").orElse("");
            String html = readBody(response.body(), encoding);
            if (isDiscontinuedHtml(html)) {
                log.info("[RetailPriceFetcher] Detected discontinued product on retail page url={}", productUrl);
                return new FetchAttempt(null, "Ngừng kinh doanh trên trang nguồn", false, true);
            }
            if ("FPTSHOP".equals(detectRetailer(productUrl).code())) {
                FptVariantResolution resolution = resolveFptVariantFromHtml(html, productUrl, expectedVariantText);
                if (resolution.status() == FptVariantStatus.MISMATCH) {
                    log.warn("[RetailPriceFetcher] FPT variant mismatch for url={}, hint={}", productUrl, expectedVariantText);
                    return new FetchAttempt(null, "FPT Shop không có phiên bản RAM/ROM khớp với sản phẩm", false, false);
                }
                if (resolution.status() == FptVariantStatus.MATCHED && resolution.price() != null) {
                    return new FetchAttempt(resolution.price(), null, false);
                }
            }
            Optional<FetchedRetailPrice> parsed = extractPriceFromHtml(html, productUrl, expectedVariantText);
            if (parsed.isEmpty()) {
                log.warn("[RetailPriceFetcher] Unable to parse price from HTML for url={}", productUrl);
                return new FetchAttempt(null, "Không đọc được giá từ HTML trang nguồn", false);
            }
            return new FetchAttempt(parsed.get(), null, false);
        } catch (HttpTimeoutException ex) {
            log.warn("[RetailPriceFetcher] Timeout ({}s) for url={}", timeoutSeconds, productUrl);
            return new FetchAttempt(null, "Hết thời gian chờ kết nối (" + timeoutSeconds + "s)", true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchAttempt(null, "Tiến trình bị gián đoạn", false);
        } catch (Exception ex) {
            log.warn("[RetailPriceFetcher] Failed to fetch url={}: {}", productUrl, ex.getMessage());
            return new FetchAttempt(null, "Lỗi kết nối: " + ex.getClass().getSimpleName(), true);
        }
    }

    public Optional<FetchedRetailPrice> extractPriceFromHtml(String html, String sourceUrl) {
        return extractPriceFromHtml(html, sourceUrl, null);
    }

    public Optional<FetchedRetailPrice> extractPriceFromHtml(String html, String sourceUrl, String expectedVariantText) {
        if (html == null || html.isBlank()) {
            return Optional.empty();
        }

        if ("FPTSHOP".equals(detectRetailer(sourceUrl).code())) {
            FptVariantResolution resolution = resolveFptVariantFromHtml(html, sourceUrl, expectedVariantText);
            if (resolution.status() == FptVariantStatus.MISMATCH) {
                return Optional.empty();
            }
            if (resolution.status() == FptVariantStatus.MATCHED && resolution.price() != null) {
                return Optional.of(resolution.price());
            }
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

        Long originalPrice = extractOriginalPriceFromHtml(html, currentPrice);
        boolean inStock = !OUT_OF_STOCK_JSONLD_PATTERN.matcher(html).find()
                || INSTOCK_JSONLD_PATTERN.matcher(html).find();

        return Optional.of(buildFetchedPrice(sourceUrl, currentPrice, originalPrice, inStock));
    }

    private FetchedRetailPrice buildFetchedPrice(String sourceUrl, Long currentPrice, Long originalPrice, boolean inStock) {
        Long normalizedOriginal = PriceHistoryService.normalizeOriginalPrice(currentPrice, originalPrice);
        Integer discountPct = PriceHistoryService.computeDiscountPercent(currentPrice, normalizedOriginal);
        RetailerInfo retailer = detectRetailer(sourceUrl);
        String label = "OTHER".equals(retailer.code()) ? extractHostLabel(sourceUrl) : retailer.name();
        String note = discountPct != null
                ? String.format("Đồng bộ tự động (%s, giảm %d%%)", label, discountPct)
                : String.format("Đồng bộ tự động (%s)", label);
        return new FetchedRetailPrice(currentPrice, normalizedOriginal, note, inStock);
    }

    private Long extractOriginalPriceFromHtml(String html, long currentPrice) {
        Long originalPrice = extractOriginalPriceFromDel(html, currentPrice);
        if (originalPrice == null) {
            Long legacyOld = extractFirstValidPrice(LEGACY_OLD_PATTERN, html);
            if (legacyOld != null && legacyOld > currentPrice && legacyOld <= Math.round(currentPrice * 2.5)) {
                originalPrice = legacyOld;
            }
        }
        if (originalPrice == null) {
            Matcher jm = JSON_ORIG_PRICE_PATTERN.matcher(html);
            while (jm.find()) {
                Long candidate = parseVndDigits(jm.group(1));
                if (candidate != null && candidate > currentPrice && candidate <= Math.round(currentPrice * 2.5)) {
                    originalPrice = candidate;
                    break;
                }
            }
        }
        return originalPrice;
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

    public static String buildVariantHint(String productName, Map<String, Object> specs) {
        StringBuilder sb = new StringBuilder();
        if (productName != null && !productName.isBlank()) {
            sb.append(productName.trim());
        }
        if (specs != null) {
            String ramPart = formatSpecCapacityToken(specs.get("ram"), false);
            if (ramPart != null) {
                if (!sb.isEmpty()) sb.append(' ');
                sb.append(ramPart);
            }
            String storagePart = formatSpecCapacityToken(specs.get("storage"), true);
            if (storagePart != null) {
                if (!sb.isEmpty()) sb.append(' ');
                sb.append(storagePart);
            }
        }
        return sb.toString().trim();
    }

    private static String formatSpecCapacityToken(Object raw, boolean allowTb) {
        if (raw == null) return null;
        if (raw instanceof Number num) {
            long val = Math.round(num.doubleValue());
            if (val <= 0) return null;
            if (allowTb && val >= 1024 && val % 1024 == 0) {
                return (val / 1024) + "TB";
            }
            return val + "GB";
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("gb") || lower.contains("tb")) {
            return text;
        }
        try {
            long val = Long.parseLong(text);
            if (val <= 0) return null;
            if (allowTb && val >= 1024 && val % 1024 == 0) {
                return (val / 1024) + "TB";
            }
            return val + "GB";
        } catch (NumberFormatException ignored) {
            return text;
        }
    }

    private enum FptVariantStatus {
        NOT_APPLICABLE,
        MATCHED,
        MISMATCH
    }

    private record FptVariantResolution(FptVariantStatus status, FetchedRetailPrice price) {}

    private record FptSpecItem(
            String code,
            String displayName,
            String name,
            Long price,
            int inventory,
            boolean isDefaultSku,
            Integer romGb,
            Integer ramGb
    ) {}

    private record RenderedJsonLdInfo(String sku, Long price) {}

    private record FptRscOrigLookup(boolean explicitlyFound, Long originalPrice) {}

    private FptRscOrigLookup findFptRscOriginalPrice(String rsc, long currentPrice) {
        if (rsc == null || rsc.isEmpty()) {
            return new FptRscOrigLookup(false, null);
        }
        Matcher m = FPT_RSC_PRICE_BLOCK_PATTERN.matcher(rsc);
        while (m.find()) {
            Long listPrice = parseVndDigits(m.group(1));
            Long finalPrice = parseVndDigits(m.group(2));
            long discount = 0L;
            try {
                discount = Long.parseLong(m.group(3));
            } catch (NumberFormatException ignored) {
                discount = 0L;
            }
            if (finalPrice != null && finalPrice == currentPrice) {
                if (discount > 0 && listPrice != null && listPrice > currentPrice && listPrice <= Math.round(currentPrice * 2.5)) {
                    return new FptRscOrigLookup(true, listPrice);
                }
                if (discount == 0) {
                    return new FptRscOrigLookup(true, null);
                }
            }
        }
        return new FptRscOrigLookup(false, null);
    }

    private FptVariantResolution resolveFptVariantFromHtml(String html, String sourceUrl, String expectedVariantText) {
        String targetSku = extractSkuParam(sourceUrl);
        Integer targetStorageGb = extractStorageGb(expectedVariantText);
        Integer targetRamGb = extractRamGb(expectedVariantText, targetStorageGb);

        if (targetStorageGb == null && targetRamGb == null && targetSku == null) {
            return new FptVariantResolution(FptVariantStatus.NOT_APPLICABLE, null);
        }

        String rsc = decodeNextFChunks(html);
        if (rsc.isEmpty()) {
            return new FptVariantResolution(FptVariantStatus.NOT_APPLICABLE, null);
        }

        List<FptSpecItem> specItems = extractFptSpecItems(rsc);
        if (specItems.isEmpty()) {
            return new FptVariantResolution(FptVariantStatus.NOT_APPLICABLE, null);
        }

        List<FptSpecItem> candidates;
        if (targetStorageGb != null || targetRamGb != null) {
            boolean anyRomDeclared = specItems.stream().anyMatch(it -> it.romGb() != null);
            List<FptSpecItem> filtered = new ArrayList<>();
            for (FptSpecItem item : specItems) {
                if (targetStorageGb != null && item.romGb() != null && !Objects.equals(item.romGb(), targetStorageGb)) {
                    continue;
                }
                if (targetRamGb != null && item.ramGb() != null && !Objects.equals(item.ramGb(), targetRamGb)) {
                    continue;
                }
                filtered.add(item);
            }
            if (targetStorageGb != null && anyRomDeclared && filtered.isEmpty()) {
                return new FptVariantResolution(FptVariantStatus.MISMATCH, null);
            }
            candidates = filtered;
        } else {
            candidates = specItems;
        }

        if (candidates.isEmpty()) {
            return new FptVariantResolution(FptVariantStatus.NOT_APPLICABLE, null);
        }

        FptSpecItem matched = selectBestFptCandidate(candidates, specItems, targetSku, targetStorageGb, targetRamGb);
        if (matched == null || matched.price() == null || matched.price() < 1000L) {
            return new FptVariantResolution(FptVariantStatus.NOT_APPLICABLE, null);
        }

        boolean inStock = matched.inventory() > 0;
        RenderedJsonLdInfo jsonLdInfo = extractRenderedJsonLdInfo(html);
        String renderedSku = jsonLdInfo.sku();
        if (renderedSku == null || renderedSku.isBlank()) {
            renderedSku = specItems.stream()
                    .filter(FptSpecItem::isDefaultSku)
                    .map(FptSpecItem::code)
                    .findFirst()
                    .orElse(null);
        }
        Integer renderedRomGb = null;
        if (renderedSku != null) {
            String finalRenderedSku = renderedSku;
            renderedRomGb = specItems.stream()
                    .filter(it -> finalRenderedSku.equalsIgnoreCase(it.code()))
                    .map(FptSpecItem::romGb)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        }

        boolean sameVariantAsRenderedPage = (renderedSku != null && matched.code().equalsIgnoreCase(renderedSku))
                || (matched.romGb() != null && renderedRomGb != null && matched.romGb().equals(renderedRomGb));

        Long originalPrice = null;
        if (sameVariantAsRenderedPage && inStock) {
            FptRscOrigLookup rscOrig = findFptRscOriginalPrice(rsc, matched.price());
            if (rscOrig.explicitlyFound()) {
                originalPrice = rscOrig.originalPrice();
            } else {
                originalPrice = extractOriginalPriceFromHtml(html, matched.price());
            }
        }

        return new FptVariantResolution(
                FptVariantStatus.MATCHED,
                buildFetchedPrice(sourceUrl, matched.price(), originalPrice, inStock)
        );
    }

    private FptSpecItem selectBestFptCandidate(
            List<FptSpecItem> candidates,
            List<FptSpecItem> allSpecItems,
            String targetSku,
            Integer targetStorageGb,
            Integer targetRamGb) {
        if (targetStorageGb == null && targetRamGb == null && targetSku != null) {
            Optional<FptSpecItem> exact = allSpecItems.stream()
                    .filter(it -> targetSku.equalsIgnoreCase(it.code()))
                    .findFirst();
            if (exact.isPresent()) {
                FptSpecItem targetItem = exact.get();
                if (targetItem.inventory() > 0 && targetItem.price() != null && targetItem.price() >= 1000L) {
                    return targetItem;
                }
                // Sibling color with same RAM/ROM that is in stock
                Optional<FptSpecItem> siblingInStock = allSpecItems.stream()
                        .filter(it -> it.inventory() > 0 && it.price() != null && it.price() >= 1000L)
                        .filter(it -> Objects.equals(it.romGb(), targetItem.romGb())
                                && Objects.equals(it.ramGb(), targetItem.ramGb()))
                        .min(Comparator.comparingLong(FptSpecItem::price)
                                .thenComparing(Comparator.comparing(FptSpecItem::isDefaultSku).reversed())
                                .thenComparing(Comparator.comparingInt(FptSpecItem::inventory).reversed()));
                if (siblingInStock.isPresent()) {
                    return siblingInStock.get();
                }
                if (targetItem.price() != null && targetItem.price() >= 1000L) {
                    return targetItem;
                }
            }
        }

        if (targetSku != null) {
            Optional<FptSpecItem> pinnedInStock = candidates.stream()
                    .filter(it -> targetSku.equalsIgnoreCase(it.code())
                            && it.inventory() > 0
                            && it.price() != null
                            && it.price() >= 1000L)
                    .findFirst();
            if (pinnedInStock.isPresent()) {
                return pinnedInStock.get();
            }
        }

        Optional<FptSpecItem> bestInStock = candidates.stream()
                .filter(it -> it.inventory() > 0 && it.price() != null && it.price() >= 1000L)
                .min(Comparator.comparingLong(FptSpecItem::price)
                        .thenComparing(it -> !(targetSku != null && targetSku.equalsIgnoreCase(it.code())))
                        .thenComparing(it -> !it.isDefaultSku())
                        .thenComparing(Comparator.comparingInt(FptSpecItem::inventory).reversed()));
        if (bestInStock.isPresent()) {
            return bestInStock.get();
        }

        return candidates.stream()
                .filter(it -> it.price() != null && it.price() >= 1000L)
                .min(Comparator.comparing((FptSpecItem it) -> !(targetSku != null && targetSku.equalsIgnoreCase(it.code())))
                        .thenComparingLong(FptSpecItem::price)
                        .thenComparing(it -> !it.isDefaultSku()))
                .orElse(null);
    }

    private String decodeNextFChunks(String html) {
        if (html == null || !html.contains(NEXT_F_CHUNK_PREFIX)) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        int len = html.length();
        int cursor = 0;
        while (cursor < len) {
            int pos = html.indexOf(NEXT_F_CHUNK_PREFIX, cursor);
            if (pos < 0) {
                break;
            }
            int strStart = pos + NEXT_F_CHUNK_PREFIX.length();
            int i = strStart;
            boolean closed = false;
            while (i < len) {
                char ch = html.charAt(i);
                if (ch == '\\') {
                    i += 2;
                    continue;
                }
                if (ch == '"') {
                    closed = true;
                    break;
                }
                i++;
            }
            if (!closed) {
                break;
            }
            String rawEscaped = html.substring(strStart, i);
            try {
                String decoded = objectMapper.readValue("\"" + rawEscaped + "\"", String.class);
                if (decoded != null && !decoded.isEmpty()) {
                    out.append(decoded).append('\n');
                }
            } catch (Exception ignored) {
                // Skip non-JSON chunk cleanly
            }
            cursor = i + 1;
        }
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    private List<FptSpecItem> extractFptSpecItems(String rsc) {
        Matcher m = VARIANTS_ARRAY_START_PATTERN.matcher(rsc);
        while (m.find()) {
            String arrayJson = extractBalancedJsonArray(rsc, m.end() - 1);
            if (arrayJson == null || !arrayJson.contains("\"propertyName\"")) {
                continue;
            }
            try {
                Object parsed = objectMapper.readValue(arrayJson, Object.class);
                if (!(parsed instanceof List<?> groups) || groups.isEmpty()) {
                    continue;
                }
                Map<String, FptSpecItem> byCode = new LinkedHashMap<>();
                for (Object grpObj : groups) {
                    if (!(grpObj instanceof Map<?, ?> rawGrp)) continue;
                    Map<String, Object> grp = (Map<String, Object>) rawGrp;
                    String prop = rawString(grp.get("propertyName"));
                    String dispName = rawString(grp.get("displayName"));
                    String propLower = prop.toLowerCase(Locale.ROOT);
                    String dispLower = foldAscii(dispName);

                    boolean isSpecGroup = FPT_SPEC_PROPS.contains(propLower)
                            || dispLower.contains("dung luong")
                            || dispLower.contains("bo nho")
                            || dispLower.contains("phien ban");
                    if (!isSpecGroup) {
                        continue;
                    }
                    boolean isStorageGroup = FPT_STORAGE_PROPS.contains(propLower)
                            || dispLower.contains("dung luong")
                            || dispLower.contains("bo nho");

                    Object valuesObj = grp.get("values");
                    if (!(valuesObj instanceof List<?> values)) continue;
                    for (Object valObj : values) {
                        if (!(valObj instanceof Map<?, ?> rawVal)) continue;
                        Map<String, Object> valMap = (Map<String, Object>) rawVal;
                        Integer groupRomGb = isStorageGroup
                                ? parseGroupStorageGb(rawString(valMap.get("displayValue")), rawString(valMap.get("value")))
                                : null;

                        Object itemsObj = valMap.get("items");
                        if (!(itemsObj instanceof List<?> items)) continue;
                        for (Object itemObj : items) {
                            if (!(itemObj instanceof Map<?, ?> rawItem)) continue;
                            Map<String, Object> item = (Map<String, Object>) rawItem;
                            String code = rawString(item.get("code"));
                            if (code.isBlank() || byCode.containsKey(code)) {
                                continue;
                            }
                            String itemDispName = rawString(item.get("displayName"));
                            String itemName = rawString(item.get("name"));
                            String combinedName = itemDispName + " " + itemName;
                            Integer romGb = groupRomGb != null ? groupRomGb : extractStorageGb(combinedName);
                            Integer ramGb = extractRamGb(combinedName, romGb);
                            Long price = extractFptItemPrice(item.get("price"));
                            int inventory = extractFptInventory(item.get("inventory"));
                            boolean isDefaultSku = Boolean.TRUE.equals(item.get("isDefaultSku"));
                            byCode.put(code, new FptSpecItem(code, itemDispName, itemName, price, inventory, isDefaultSku, romGb, ramGb));
                        }
                    }
                }
                if (!byCode.isEmpty()) {
                    return new ArrayList<>(byCode.values());
                }
            } catch (Exception ignored) {
                // Continue searching if another variants array exists
            }
        }
        return List.of();
    }

    private static String extractBalancedJsonArray(String text, int startIdx) {
        if (startIdx < 0 || startIdx >= text.length() || text.charAt(startIdx) != '[') {
            return null;
        }
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        int limit = Math.min(text.length(), startIdx + 800_000);
        for (int i = startIdx; i < limit; i++) {
            char ch = text.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (ch == '\\') {
                    esc = true;
                } else if (ch == '"') {
                    inStr = false;
                }
            } else {
                if (ch == '"') {
                    inStr = true;
                } else if (ch == '[') {
                    depth++;
                } else if (ch == ']') {
                    depth--;
                    if (depth == 0) {
                        return text.substring(startIdx, i + 1);
                    }
                }
            }
        }
        return null;
    }

    private RenderedJsonLdInfo extractRenderedJsonLdInfo(String html) {
        Matcher matcher = LD_JSON_PATTERN.matcher(html);
        while (matcher.find()) {
            String rawJson = matcher.group(1);
            if (rawJson == null || rawJson.isBlank()) {
                continue;
            }
            try {
                Object parsed = objectMapper.readValue(rawJson.trim(), Object.class);
                RenderedJsonLdInfo info = findProductInfoInJsonLd(parsed);
                if (info != null) {
                    return info;
                }
            } catch (Exception ignored) {
                // Skip malformed JSON-LD
            }
        }
        return new RenderedJsonLdInfo(null, null);
    }

    @SuppressWarnings("unchecked")
    private RenderedJsonLdInfo findProductInfoInJsonLd(Object node) {
        if (node instanceof List<?> list) {
            for (Object item : list) {
                RenderedJsonLdInfo info = findProductInfoInJsonLd(item);
                if (info != null) {
                    return info;
                }
            }
            return null;
        }
        if (!(node instanceof Map<?, ?> rawMap)) {
            return null;
        }
        Map<String, Object> map = (Map<String, Object>) rawMap;
        String type = map.get("@type") != null ? String.valueOf(map.get("@type")) : "";
        if ("Product".equalsIgnoreCase(type)) {
            String sku = map.get("sku") != null ? String.valueOf(map.get("sku")) : null;
            Long price = extractOfferPrice(map.get("offers"));
            if ((sku != null && !sku.isBlank()) || price != null) {
                return new RenderedJsonLdInfo(sku, price);
            }
        }
        if (map.containsKey("@graph")) {
            return findProductInfoInJsonLd(map.get("@graph"));
        }
        return null;
    }

    static Integer extractStorageGb(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String low = foldAscii(text);
        Matcher pair = PAIR_RAM_ROM_PATTERN.matcher(low);
        if (pair.find()) {
            int val = Integer.parseInt(pair.group(2));
            return "tb".equals(pair.group(3)) ? val * 1024 : val;
        }
        int best = -1;
        Matcher m = STORAGE_UNIT_PATTERN.matcher(low);
        while (m.find()) {
            double num = Double.parseDouble(m.group(1));
            int gb = (int) Math.round("tb".equals(m.group(2)) ? num * 1024.0 : num);
            if (gb >= 64 && gb > best) {
                best = gb;
            }
        }
        return best > 0 ? best : null;
    }

    static Integer extractRamGb(String text, Integer knownRomGb) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String low = foldAscii(text);
        Matcher pair = PAIR_RAM_ROM_PATTERN.matcher(low);
        if (pair.find()) {
            int r = Integer.parseInt(pair.group(1));
            if (r >= 2 && r <= 128) {
                return r;
            }
        }
        Integer inferredStorage = knownRomGb != null ? knownRomGb : extractStorageGb(low);
        Matcher m = RAM_GB_PATTERN.matcher(low);
        while (m.find()) {
            int r = Integer.parseInt(m.group(1));
            if (r < 2 || r > 64) {
                continue;
            }
            if (inferredStorage != null) {
                if (r < inferredStorage && (r <= 32 || r == 48 || r == 64)) {
                    return r;
                }
            } else if (r <= 32) {
                return r;
            }
        }
        return null;
    }

    private static Integer parseGroupStorageGb(String displayValue, String rawValue) {
        Integer fromDisp = extractStorageGb(displayValue);
        if (fromDisp != null) {
            return fromDisp;
        }
        if (rawValue != null && !rawValue.isBlank()) {
            String trimmed = rawValue.trim();
            if (trimmed.matches("\\d+")) {
                int val = Integer.parseInt(trimmed);
                if (val >= 32) {
                    return val;
                }
            } else {
                return extractStorageGb(trimmed);
            }
        }
        return null;
    }

    private static Long extractFptItemPrice(Object rawPrice) {
        if (rawPrice instanceof Number num) {
            long val = Math.round(num.doubleValue());
            return val >= 1000L ? val : null;
        }
        return rawPrice != null ? parseVndDigits(String.valueOf(rawPrice)) : null;
    }

    private static int extractFptInventory(Object rawInventory) {
        if (rawInventory instanceof Number num) {
            return num.intValue();
        }
        if (rawInventory != null) {
            try {
                return Integer.parseInt(String.valueOf(rawInventory).trim());
            } catch (NumberFormatException ignored) {
                // default to in stock when omitted
            }
        }
        return 1;
    }

    private static String extractSkuParam(String sourceUrl) {
        if (sourceUrl == null) return null;
        Matcher m = SKU_PARAM_PATTERN.matcher(sourceUrl);
        return m.find() ? m.group(1) : null;
    }

    private static String rawString(Object obj) {
        return obj != null ? String.valueOf(obj).trim() : "";
    }

    private static String foldAscii(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String norm = Normalizer.normalize(text, Normalizer.Form.NFKD);
        StringBuilder sb = new StringBuilder(norm.length());
        for (int i = 0; i < norm.length(); i++) {
            char ch = norm.charAt(i);
            if (Character.getType(ch) == Character.NON_SPACING_MARK) {
                continue;
            }
            if (ch == 'đ' || ch == 'Đ') {
                sb.append('d');
            } else {
                sb.append(Character.toLowerCase(ch));
            }
        }
        return sb.toString().trim();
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
