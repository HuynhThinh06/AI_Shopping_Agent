package com.shoppingagent.search;

import com.shoppingagent.admin.UserRepository;
import com.shoppingagent.product.CategoryRepository;
import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.product.ProductSpecRepository;
import com.shoppingagent.search.dto.ExtractedCriteria;
import com.shoppingagent.search.dto.RankedProduct;
import com.shoppingagent.search.dto.SearchRequest;
import com.shoppingagent.search.dto.SearchResponse;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.SearchQuery;
import com.shoppingagent.shared.entity.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Orchestrator cho luồng tìm kiếm end-to-end:
 *
 *   queryText → [QueryParser] → ExtractedCriteria
 *             → [ProductRepo / ProductSpecRepo (GIN Index)] → List<Product> ứng viên
 *             → [Ranker]      → List<RankedProduct>
 *             → Lưu SearchQuery + SearchResult vào DB
 *             → SearchResponse
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SearchService {

    private final QueryParserService queryParserService;
    private final RankingService rankingService;
    private final LLMRerankingService llmRerankingService;
    private final ProductRepository productRepository;
    private final ProductSpecRepository productSpecRepository;
    private final CategoryRepository categoryRepository;
    private final SearchQueryRepository searchQueryRepository;
    private final SearchResultRepository searchResultRepository;
    private final UserRepository userRepository;

    @Autowired(required = false)
    private com.shoppingagent.shared.llm.GeminiClient geminiClient;

    @Value("${search.llm-reranking.enabled:false}")
    private boolean llmRerankingEnabled;

    @Value("${search.llm-reranking.persona-enabled:true}")
    private boolean personaRerankingEnabled = true;

    public SearchResponse search(SearchRequest request, Long userId) {
        log.info("[Search] New query: '{}' userId={}", request.getQueryText(), userId);
        if (geminiClient != null) {
            geminiClient.clearPendingLogs();
        }

        try {
            // ── Bước 1: Xác định ngành hàng ──────────────────────────────────
        String categoryCode = detectCategory(request.getQueryText());

        // ── Bước 2: LLM trích xuất ràng buộc ──────────────────────────────────
        ExtractedCriteria criteria = queryParserService.parse(request.getQueryText(), categoryCode);

        // ── Bước 3: Lấy sản phẩm ứng viên từ DB ──────────────────────────────
        List<Product> candidates;
        boolean hasMultiBrand = criteria.getBrand() != null && criteria.getBrand().contains(",");
        if ((criteria.getRequiredSpecs() != null && !criteria.getRequiredSpecs().isEmpty()) || hasMultiBrand) {
            // Có specs hoặc lọc nhiều thương hiệu → dùng native SQL với GIN index & multi-brand OR tại DB level
            candidates = filterExcludedBrands(
                    productSpecRepository.findCandidatesWithSpecs(
                            categoryCode,
                            criteria.getBrand(),
                            criteria.getBudgetMin(),
                            criteria.getBudgetMax(),
                            criteria.getRequiredSpecs()
                    ),
                    criteria
            );
            log.debug("[Search] Found {} candidates (GIN-filtered by specs: {}, brand: {}, excludedBrands: {})",
                    candidates.size(), criteria.getRequiredSpecs() != null ? criteria.getRequiredSpecs().keySet() : "[]", criteria.getBrand(), criteria.getExcludedBrands());

            // Fallback Relaxation: Nếu lọc cứng đồng thời cả specs lẫn budget ra 0 kết quả (Over-constrained query),
            // nới lỏng điều kiện lọc specs tại tầng DB và nới ngân sách tối đa 40% để tìm sản phẩm tiệm cận nhất.
            if (candidates.isEmpty()) {
                log.info("[Search] 0 candidates with strict specs filter. Falling back to relaxed budget candidates for brand: {}...", criteria.getBrand());
                Long relaxedMax = criteria.getBudgetMax() != null ? (long) (criteria.getBudgetMax() * 1.40) : null;
                candidates = filterExcludedBrands(
                        hasMultiBrand
                                ? productSpecRepository.findCandidatesWithSpecs(categoryCode, criteria.getBrand(), criteria.getBudgetMin(), relaxedMax, java.util.Collections.emptyMap())
                                : productRepository.findCandidates(categoryCode, criteria.getBrand(), criteria.getBudgetMin(), relaxedMax),
                        criteria
                );
            }
        } else {
            // Không có specs → query cơ bản (chỉ lọc category + brand + price)
            candidates = filterExcludedBrands(
                    productRepository.findCandidates(
                            categoryCode,
                            criteria.getBrand(),
                            criteria.getBudgetMin(),
                            criteria.getBudgetMax()
                    ),
                    criteria
            );
            log.debug("[Search] Found {} candidates (no spec filter, brand: {}, excludedBrands: {})",
                    candidates.size(), criteria.getBrand(), criteria.getExcludedBrands());
        }

        // Nếu vẫn không có ứng viên nào (ngân sách quá thấp), fallback lấy toàn bộ sản phẩm cùng hãng, hoặc cùng ngành hàng
        if (candidates.isEmpty()) {
            log.info("[Search] Still 0 candidates. Falling back for brand: {} or category: {}", criteria.getBrand(), categoryCode);
            if (criteria.getBrand() != null && !criteria.getBrand().isBlank()) {
                candidates = filterExcludedBrands(
                        hasMultiBrand
                                ? productSpecRepository.findCandidatesWithSpecs(categoryCode, criteria.getBrand(), null, null, java.util.Collections.emptyMap())
                                : productRepository.findCandidates(categoryCode, criteria.getBrand(), null, null),
                        criteria
                );
            }
            if (candidates.isEmpty()) {
                candidates = filterExcludedBrands(
                        productRepository.findCandidates(categoryCode, null, null, null),
                        criteria
                );
            }
        }

        // Loại bỏ điện thoại phổ thông ("cục gạch") trừ khi khách hàng có nhu cầu nghe gọi cơ bản / ngân sách siêu rẻ
        candidates = filterFeaturePhones(candidates, request.getQueryText(), criteria, categoryCode);

        // Lọc 5G nếu khách hàng yêu cầu rõ "5G" trên điện thoại (kèm safety fallback nếu rỗng)
        candidates = filterBy5GIfRequested(candidates, request.getQueryText(), categoryCode);

        // Thu hẹp ứng viên theo tên dòng/model cụ thể nếu người dùng nêu rõ (vd: "Galaxy S26", "MacBook M5")
        candidates = filterByQueryModelTokens(candidates, request.getQueryText());

        // ── Bước 4: Lấy trọng số xếp hạng từ DB ──────────────────────────────
        Map<String, Double> weights = categoryRepository.findWeightsByCategoryCode(categoryCode.toLowerCase());

        // ── Bước 5: Xếp hạng DSS MCDM & Tái xếp hạng LLM ──────────────────────
        boolean hasComplexNegation = shouldRerankWithLLM(request.getQueryText())
                || (criteria.getExcludedBrands() != null && !criteria.getExcludedBrands().isEmpty());
        boolean hasPersonaIntent = personaRerankingEnabled && shouldRerankForPersona(criteria);
        boolean willRerank = (llmRerankingEnabled || hasComplexNegation || hasPersonaIntent) && candidates.size() > 1;

        List<RankedProduct> ranked;
        if (willRerank) {
            List<RankedProduct> fullRanked = rankingService.rank(candidates, criteria, weights, candidates.size());
            int poolLimit = Math.min(20, Math.max(request.getTopK() + 6, 16));
            List<RankedProduct> rerankPool = buildStratifiedRerankPool(fullRanked, poolLimit);
            log.info("[Search] Running LLM reranking (enabled={}, hasComplexNegation={}, hasPersonaIntent={}, poolSize={})",
                    llmRerankingEnabled, hasComplexNegation, hasPersonaIntent, rerankPool.size());
            try {
                ranked = llmRerankingService.rerank(request.getQueryText(), categoryCode, rerankPool, request.getTopK());
            } catch (Exception e) {
                log.warn("[Search] LLM Reranking failed, using DSS ranking: {}", e.getMessage());
                ranked = fullRanked.stream().limit(request.getTopK()).collect(Collectors.toList());
                for (int i = 0; i < ranked.size(); i++) {
                    ranked.get(i).setRankPosition(i + 1);
                }
            }
        } else {
            ranked = rankingService.rank(candidates, criteria, weights, request.getTopK());
        }

        // ── Bước 6: Lưu SearchQuery + SearchResult vào DB ─────────────────────
        SearchQuery savedQuery = persistSearchQueryAndResults(request, userId, criteria, categoryCode, ranked);

        return SearchResponse.builder()
                .queryId(savedQuery.getId())
                .extractedCriteria(criteria)
                .results(ranked)
                .totalMatched(candidates.size())
                .build();
        } finally {
            if (geminiClient != null) {
                geminiClient.clearPendingLogs();
            }
        }
    }

    public SearchQuery persistSearchQueryAndResults(SearchRequest request, Long userId,
                                                    ExtractedCriteria criteria, String categoryCode,
                                                    List<RankedProduct> ranked) {
        SearchQuery savedQuery = saveSearchQuery(request, userId, criteria, categoryCode);
        if (geminiClient != null) {
            geminiClient.bindLogsToSearchQuery(savedQuery);
        }
        searchResultRepository.saveAll(ranked, savedQuery.getId());
        return savedQuery;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private List<Product> filterExcludedBrands(List<Product> candidates, ExtractedCriteria criteria) {
        if (candidates == null || candidates.isEmpty() || criteria == null
                || criteria.getExcludedBrands() == null || criteria.getExcludedBrands().isEmpty()) {
            return candidates != null ? candidates : List.of();
        }
        return candidates.stream()
                .filter(product -> !isProductFromExcludedBrand(product, criteria.getExcludedBrands()))
                .collect(Collectors.toList());
    }

    private boolean isProductFromExcludedBrand(Product product, List<String> excludedBrands) {
        if (product == null) return false;
        String pb = product.getBrand() != null ? product.getBrand().trim().toLowerCase() : "";
        String pn = product.getName() != null ? product.getName().trim().toLowerCase() : "";
        for (String excluded : excludedBrands) {
            if (excluded == null || excluded.isBlank()) continue;
            String ex = excluded.trim().toLowerCase();
            if ("apple".equals(ex) || "macbook".equals(ex) || "mac".equals(ex)) {
                if (pb.contains("macbook") || pb.contains("apple") || pn.contains("macbook")) {
                    return true;
                }
            } else if ("iphone".equals(ex)) {
                if (pb.contains("iphone") || pb.contains("apple") || pn.contains("iphone")) {
                    return true;
                }
            } else {
                if ((!pb.isEmpty() && (pb.equals(ex) || pb.contains(ex)))
                        || (!pn.isEmpty() && pn.contains(ex))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean shouldRerankWithLLM(String queryText) {
        if (queryText == null) return false;
        String lower = queryText.toLowerCase();
        return lower.contains("không phải") || lower.contains("không lấy")
                || lower.contains("không mua") || lower.contains("không thích")
                || lower.contains("ngoại trừ") || lower.contains("trừ hãng")
                || lower.contains("trừ ") || lower.contains("loại trừ")
                || lower.contains("tránh") || lower.contains("tốt hơn")
                || lower.contains("so với");
    }

    boolean shouldRerankForPersona(ExtractedCriteria criteria) {
        return criteria != null && criteria.getTarget() != null && !criteria.getTarget().isBlank();
    }

    List<Product> filterFeaturePhones(List<Product> candidates,
                                      String queryText,
                                      ExtractedCriteria criteria,
                                      String categoryCode) {
        if (!"phone".equalsIgnoreCase(categoryCode)
                || candidates == null
                || candidates.isEmpty()
                || DeviceClassificationHelper.wantsFeaturePhone(queryText, criteria)) {
            return candidates != null ? candidates : List.of();
        }

        List<Product> smartphones = candidates.stream()
                .filter(p -> !DeviceClassificationHelper.isFeaturePhone(p))
                .collect(Collectors.toList());

        if (smartphones.isEmpty()) {
            log.info("[Search] Feature-phone filter would empty candidates ({} items); keeping original pool as safety fallback",
                    candidates.size());
            return candidates;
        }
        int removed = candidates.size() - smartphones.size();
        if (removed > 0) {
            log.info("[Search] Excluded {} feature phone(s) from smartphone/persona query", removed);
        }
        return smartphones;
    }

    List<Product> filterBy5GIfRequested(List<Product> candidates, String queryText, String categoryCode) {
        if (!"phone".equalsIgnoreCase(categoryCode)
                || candidates == null
                || candidates.isEmpty()
                || queryText == null
                || queryText.isBlank()) {
            return candidates != null ? candidates : List.of();
        }
        String lower = queryText.toLowerCase(Locale.ROOT);
        if (!Pattern.compile("(?<![\\p{L}0-9])5g(?![\\p{L}0-9])", Pattern.CASE_INSENSITIVE).matcher(lower).find()) {
            return candidates;
        }
        List<Product> matched5G = candidates.stream()
                .filter(DeviceClassificationHelper::is5GPhone)
                .collect(Collectors.toList());
        if (matched5G.isEmpty()) {
            log.info("[Search] 5G filter would empty candidates ({} items); keeping original pool as safety fallback",
                    candidates.size());
            return candidates;
        }
        log.info("[Search] Filtered to {} 5G phone(s) out of {}", matched5G.size(), candidates.size());
        return matched5G;
    }

    List<RankedProduct> buildStratifiedRerankPool(List<RankedProduct> fullRanked, int poolLimit) {
        if (fullRanked == null || fullRanked.isEmpty() || poolLimit <= 0) {
            return List.of();
        }
        if (fullRanked.size() <= poolLimit) {
            return new ArrayList<>(fullRanked);
        }

        List<RankedProduct> selected = new ArrayList<>(poolLimit);
        Set<Long> selectedIds = new LinkedHashSet<>();
        Map<String, Integer> brandCounts = new HashMap<>();

        int headCount = Math.min(10, poolLimit);
        // Vòng 1: giữ đa dạng hãng ở phần đầu bảng (tối đa 2 máy mỗi hãng khi còn lựa chọn khác)
        for (RankedProduct rp : fullRanked) {
            if (selected.size() >= headCount) break;
            String bKey = rp.getBrand() != null ? rp.getBrand().trim().toLowerCase(Locale.ROOT) : "";
            if (brandCounts.getOrDefault(bKey, 0) < 2) {
                selected.add(rp);
                if (rp.getProductId() != null) selectedIds.add(rp.getProductId());
                brandCounts.merge(bKey, 1, Integer::sum);
            }
        }
        // Vòng 2: điền nốt nếu tập đầu ít hãng khác nhau
        for (RankedProduct rp : fullRanked) {
            if (selected.size() >= headCount) break;
            if (!containsRankedProduct(selected, selectedIds, rp)) {
                selected.add(rp);
                if (rp.getProductId() != null) selectedIds.add(rp.getProductId());
                String bKey = rp.getBrand() != null ? rp.getBrand().trim().toLowerCase(Locale.ROOT) : "";
                brandCounts.merge(bKey, 1, Integer::sum);
            }
        }

        List<RankedProduct> remaining = new ArrayList<>();
        double minLog = Double.POSITIVE_INFINITY;
        double maxLog = Double.NEGATIVE_INFINITY;
        for (RankedProduct rp : fullRanked) {
            if (containsRankedProduct(selected, selectedIds, rp)) continue;
            remaining.add(rp);
            if (rp.getPrice() != null && rp.getPrice() > 0) {
                double lp = Math.log(rp.getPrice().doubleValue());
                if (lp < minLog) minLog = lp;
                if (lp > maxLog) maxLog = lp;
            }
        }

        if (!remaining.isEmpty() && Double.isFinite(minLog) && Double.isFinite(maxLog) && maxLog > minLog) {
            double span = maxLog - minLog;
            double cut1 = minLog + span / 3.0;
            double cut2 = minLog + 2.0 * span / 3.0;

            List<RankedProduct> lowTier = new ArrayList<>();
            List<RankedProduct> midTier = new ArrayList<>();
            List<RankedProduct> highTier = new ArrayList<>();
            for (RankedProduct rp : remaining) {
                if (rp.getPrice() == null || rp.getPrice() <= 0) {
                    midTier.add(rp);
                    continue;
                }
                double lp = Math.log(rp.getPrice().doubleValue());
                if (lp <= cut1) {
                    lowTier.add(rp);
                } else if (lp <= cut2) {
                    midTier.add(rp);
                } else {
                    highTier.add(rp);
                }
            }

            List<List<RankedProduct>> tiers = List.of(midTier, highTier, lowTier);
            boolean addedAny;
            do {
                addedAny = false;
                for (List<RankedProduct> tier : tiers) {
                    if (selected.size() >= poolLimit) break;
                    RankedProduct pick = pickNextStratifiedCandidate(tier, selected, selectedIds, brandCounts);
                    if (pick != null) {
                        selected.add(pick);
                        if (pick.getProductId() != null) selectedIds.add(pick.getProductId());
                        String bKey = pick.getBrand() != null ? pick.getBrand().trim().toLowerCase(Locale.ROOT) : "";
                        brandCounts.merge(bKey, 1, Integer::sum);
                        addedAny = true;
                    }
                }
            } while (addedAny && selected.size() < poolLimit);
        }

        for (RankedProduct rp : remaining) {
            if (selected.size() >= poolLimit) break;
            if (!containsRankedProduct(selected, selectedIds, rp)) {
                selected.add(rp);
                if (rp.getProductId() != null) selectedIds.add(rp.getProductId());
            }
        }

        return selected;
    }

    private RankedProduct pickNextStratifiedCandidate(List<RankedProduct> tier,
                                                        List<RankedProduct> selected,
                                                        Set<Long> selectedIds,
                                                        Map<String, Integer> brandCounts) {
        RankedProduct fallback = null;
        for (RankedProduct rp : tier) {
            if (containsRankedProduct(selected, selectedIds, rp)) continue;
            if (fallback == null) fallback = rp;
            String bKey = rp.getBrand() != null ? rp.getBrand().trim().toLowerCase(Locale.ROOT) : "";
            if (brandCounts.getOrDefault(bKey, 0) < 2) {
                return rp;
            }
        }
        return fallback;
    }

    private boolean containsRankedProduct(List<RankedProduct> selected, Set<Long> selectedIds, RankedProduct rp) {
        if (rp.getProductId() != null) {
            return selectedIds.contains(rp.getProductId());
        }
        return selected.stream().anyMatch(item -> Objects.equals(item, rp));
    }

    private static final List<String> EXPLICIT_LAPTOP_SUBSTRINGS = List.of(
            "laptop", "máy tính xách tay", "may tinh xach tay", "máy tính", "macbook", "mac book",
            "ultrabook", "chromebook", "galaxy book", "redmibook", "magicbook",
            "thinkpad", "ideapad", "vivobook", "zenbook", "probook", "elitebook",
            "omnibook", "pavilion", "inspiron", "latitude", "vostro", "xps",
            "aspire", "predator", "nitro", "victus", "legion", "loq", "singpc"
    );

    private static final Pattern EXPLICIT_LAPTOP_WORD_PATTERN = Pattern.compile(
            "(?<![\\p{L}0-9])(?:lap|pc|msi|rog|tuf|rtx|gtx|ryzen|core\\s+ultra|core\\s+i[3579])(?![\\p{L}0-9])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final List<String> PHONE_SUBSTRINGS = List.of(
            "điện thoại", "dien thoai", "smartphone", "di động", "di dong",
            "phone", "android", "ios", "chụp ảnh", "chụp hình", "camera", "selfie",
            "nghe gọi", "cục gạch", "phím bấm", "zalo", "tiktok", "facebook", "instagram",
            "sạc nhanh", "sạc siêu nhanh", "pin trâu", "cầm 1 tay", "bỏ túi",
            "gọi video", "chạy grab", "shipper", "người già", "người lớn tuổi",
            "pro max", "z fold", "z flip", "find x", "reno",
            "iphone", "samsung", "galaxy", "xiaomi", "redmi", "poco", "oppo",
            "vivo", "realme", "honor", "motorola", "nokia", "tecno", "nubia",
            "nothing", "masstel", "pixel", "oneplus"
    );

    private static final Pattern PHONE_WORD_PATTERN = Pattern.compile(
            "(?<![\\p{L}0-9])(?:đt|dt|dtdd|dế|5g|moto|s24|s25|s26|a07|a17|a35|a55|a56|14t|15t|16e|17e|note\\s+1[4567])(?![\\p{L}0-9])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern ALPHANUMERIC_MODEL_TOKEN_PATTERN = Pattern.compile(
            "(?<![\\p{L}0-9])([a-z]+\\d+[a-z0-9]*|\\d+[a-z]+[a-z0-9]*)(?![\\p{L}0-9])",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern EXCLUDED_SPEC_TOKEN_PATTERN = Pattern.compile(
            "^(?:\\d+(?:gb|tb|hz|mah|wh|mp|w|k|tr|g|inch)|[45]g|win\\d+|wifi\\d*|i[3579]|r[3579]|u[579]|rtx\\d+|gtx\\d+|rx\\d+)$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern SERIES_NUMBER_TOKEN_PATTERN = Pattern.compile(
            "(?<![\\p{L}0-9])(iphone|note|redmi|pixel|fold|flip|find\\s*x)\\s+(\\d{1,2}[a-z]?)(?![\\p{L}0-9])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern SUBLINE_MODEL_TOKEN_PATTERN = Pattern.compile(
            "(?<![\\p{L}0-9])(ultra|pro\\s+max|air|fe|fold|flip|redmi|poco|reno|victus|omnibook|vivobook|zenbook|thinkpad|ideapad|legion|loq|aspire|nitro|predator|inspiron|xps|vostro|pavilion)(?![\\p{L}0-9])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    String detectCategory(String queryText) {
        if (queryText == null || queryText.isBlank()) {
            return "laptop";
        }
        String lower = queryText.toLowerCase(Locale.ROOT);

        // 1. Explicit Laptop Override (trước tín hiệu phone để "Galaxy Book", "RedmiBook", "laptop chụp ảnh" giữ đúng ngành laptop)
        for (String kw : EXPLICIT_LAPTOP_SUBSTRINGS) {
            if (lower.contains(kw)) {
                return "laptop";
            }
        }
        if (EXPLICIT_LAPTOP_WORD_PATTERN.matcher(lower).find()) {
            return "laptop";
        }

        // 2. Phone Signals
        for (String kw : PHONE_SUBSTRINGS) {
            if (lower.contains(kw)) {
                return "phone";
            }
        }
        if (PHONE_WORD_PATTERN.matcher(lower).find()) {
            return "phone";
        }

        // 3. Dynamic active categories từ CSDL (hỗ trợ mở rộng Schema-less ngoài laptop/phone)
        try {
            var categories = categoryRepository.findAll();
            if (categories != null) {
                for (var cat : categories) {
                    if (cat == null || Boolean.FALSE.equals(cat.getIsActive()) || cat.getCode() == null) {
                        continue;
                    }
                    String code = cat.getCode().trim().toLowerCase(Locale.ROOT);
                    if ("laptop".equals(code) || "phone".equals(code) || code.isEmpty()) {
                        continue;
                    }
                    if (matchesWholeToken(lower, code)
                            || (cat.getName() != null && !cat.getName().isBlank()
                                && matchesWholeToken(lower, cat.getName().trim().toLowerCase(Locale.ROOT)))) {
                        return code;
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("[Search] Could not check dynamic categories: {}", ex.getMessage());
        }

        return "laptop"; // mặc định
    }

    private static boolean matchesWholeToken(String text, String token) {
        if (token == null || token.isBlank()) return false;
        Pattern p = Pattern.compile("(?<![\\p{L}0-9])" + Pattern.quote(token) + "(?![\\p{L}0-9])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return p.matcher(text).find();
    }

    List<Product> filterByQueryModelTokens(List<Product> candidates, String queryText) {
        if (candidates == null || candidates.size() <= 1 || queryText == null || queryText.isBlank()) {
            return candidates;
        }
        String lower = queryText.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();

        Set<String> primaryTokens = new LinkedHashSet<>();
        Matcher alphaMatcher = ALPHANUMERIC_MODEL_TOKEN_PATTERN.matcher(lower);
        while (alphaMatcher.find()) {
            String tok = alphaMatcher.group(1).toLowerCase(Locale.ROOT);
            if (!EXCLUDED_SPEC_TOKEN_PATTERN.matcher(tok).matches()) {
                primaryTokens.add(tok);
            }
        }

        Matcher seriesMatcher = SERIES_NUMBER_TOKEN_PATTERN.matcher(lower);
        while (seriesMatcher.find()) {
            String series = seriesMatcher.group(1).replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
            String num = seriesMatcher.group(2).toLowerCase(Locale.ROOT);
            primaryTokens.add(series + " " + num);
        }

        Set<String> allTokens = new LinkedHashSet<>(primaryTokens);
        Matcher subMatcher = SUBLINE_MODEL_TOKEN_PATTERN.matcher(lower);
        while (subMatcher.find()) {
            allTokens.add(subMatcher.group(1).replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT));
        }

        if (allTokens.isEmpty()) {
            return candidates;
        }

        List<Pattern> allPatterns = compileTokenPatterns(allTokens);
        List<Product> exactAll = new ArrayList<>();
        for (Product p : candidates) {
            if (matchesAllPatterns(p.getName(), allPatterns)) {
                exactAll.add(p);
            }
        }
        if (!exactAll.isEmpty()) {
            log.debug("[Search] Narrowed candidates by all model tokens {} -> {} items", allTokens, exactAll.size());
            return exactAll;
        }

        if (!primaryTokens.isEmpty()) {
            List<Pattern> primaryPatterns = compileTokenPatterns(primaryTokens);
            List<Product> exactPrimary = new ArrayList<>();
            for (Product p : candidates) {
                if (matchesAllPatterns(p.getName(), primaryPatterns)) {
                    exactPrimary.add(p);
                }
            }
            if (!exactPrimary.isEmpty()) {
                log.debug("[Search] Narrowed candidates by primary model tokens {} -> {} items", primaryTokens, exactPrimary.size());
                return exactPrimary;
            }
            if (primaryPatterns.size() > 1) {
                List<Product> anyPrimary = new ArrayList<>();
                for (Product p : candidates) {
                    if (matchesAnyPattern(p.getName(), primaryPatterns)) {
                        anyPrimary.add(p);
                    }
                }
                if (!anyPrimary.isEmpty()) {
                    log.debug("[Search] Narrowed candidates by any primary model token {} -> {} items", primaryTokens, anyPrimary.size());
                    return anyPrimary;
                }
            }
        }

        return candidates;
    }

    private static List<Pattern> compileTokenPatterns(Set<String> tokens) {
        List<Pattern> patterns = new ArrayList<>(tokens.size());
        for (String token : tokens) {
            patterns.add(Pattern.compile(
                    "(?<![\\p{L}0-9])" + Pattern.quote(token) + "(?![\\p{L}0-9])",
                    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
            ));
        }
        return patterns;
    }

    private static boolean matchesAllPatterns(String productName, List<Pattern> patterns) {
        if (productName == null || productName.isBlank()) {
            return false;
        }
        String norm = productName.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        for (Pattern p : patterns) {
            if (!p.matcher(norm).find()) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAnyPattern(String productName, List<Pattern> patterns) {
        if (productName == null || productName.isBlank()) {
            return false;
        }
        String norm = productName.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        for (Pattern p : patterns) {
            if (p.matcher(norm).find()) {
                return true;
            }
        }
        return false;
    }

    private SearchQuery saveSearchQuery(SearchRequest request, Long userId,
                                         ExtractedCriteria criteria, String categoryCode) {
        var category = categoryRepository.findByCode(categoryCode.toLowerCase()).orElse(null);
        User userRef = null;
        if (userId != null) {
            userRef = userRepository.findById(userId.intValue()).orElse(null);
        }

        Map<String, Object> criteriaMap = new HashMap<>();
        if (criteria != null) {
            if (criteria.getCategoryCode() != null) criteriaMap.put("categoryCode", criteria.getCategoryCode());
            if (criteria.getBrand() != null) criteriaMap.put("brand", criteria.getBrand());
            if (criteria.getExcludedBrands() != null && !criteria.getExcludedBrands().isEmpty()) {
                criteriaMap.put("excludedBrands", criteria.getExcludedBrands());
            }
            if (criteria.getBudgetMin() != null) criteriaMap.put("budgetMin", criteria.getBudgetMin());
            if (criteria.getBudgetMax() != null) criteriaMap.put("budgetMax", criteria.getBudgetMax());
            if (criteria.getTargetBudget() != null) criteriaMap.put("targetBudget", criteria.getTargetBudget());
            if (criteria.getTarget() != null) criteriaMap.put("target", criteria.getTarget());
            if (criteria.getRequiredSpecs() != null) criteriaMap.put("requiredSpecs", criteria.getRequiredSpecs());
            if (criteria.getWeightPrice() != null) criteriaMap.put("weightPrice", criteria.getWeightPrice());
            if (criteria.getWeightRating() != null) criteriaMap.put("weightRating", criteria.getWeightRating());
            if (criteria.getWeightSpec() != null) criteriaMap.put("weightSpec", criteria.getWeightSpec());
        }

        SearchQuery query = SearchQuery.builder()
                .user(userRef)
                .sessionId(request.getSessionId())
                .queryText(request.getQueryText())
                .categoryDetected(category)
                .extractedCriteria(criteriaMap)
                .isTestQuery(false)
                .build();
        return searchQueryRepository.save(query);
    }
}
