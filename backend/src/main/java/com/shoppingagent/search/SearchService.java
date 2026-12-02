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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    public SearchResponse search(SearchRequest request, Long userId) {
        log.info("[Search] New query: '{}' userId={}", request.getQueryText(), userId);
        if (geminiClient != null) {
            geminiClient.clearPendingLogs();
        }

        try {
            // ── Bước 1: Xác định ngành hàng ──────────────────────────────────
            String categoryCode = detectCategory(request.getQueryText());

            // ── Bước 2: LLM trích xuất ràng buộc ──────────────────────────────
            ExtractedCriteria criteria = queryParserService.parse(request.getQueryText(), categoryCode);

            // ── Bước 3: Lấy sản phẩm ứng viên từ DB ──────────────────────────
            List<Product> candidates;
            if (criteria.getRequiredSpecs() != null && !criteria.getRequiredSpecs().isEmpty()) {
                // Có specs → dùng native SQL với GIN index để lọc tại DB level (kết hợp brand nếu có)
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
                        candidates.size(), criteria.getRequiredSpecs().keySet(), criteria.getBrand(), criteria.getExcludedBrands());

                // Fallback Relaxation: Nếu lọc cứng đồng thời cả specs lẫn budget ra 0 kết quả (Over-constrained query),
                // nới lỏng điều kiện lọc specs tại tầng DB và nới ngân sách tối đa 40% để tìm sản phẩm tiệm cận nhất.
                if (candidates.isEmpty()) {
                    log.info("[Search] 0 candidates with strict specs filter. Falling back to relaxed budget candidates for brand: {}...", criteria.getBrand());
                    Long relaxedMax = criteria.getBudgetMax() != null ? (long) (criteria.getBudgetMax() * 1.40) : null;
                    candidates = filterExcludedBrands(
                            productRepository.findCandidates(
                                    categoryCode,
                                    criteria.getBrand(),
                                    criteria.getBudgetMin(),
                                    relaxedMax
                            ),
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
                            productRepository.findCandidates(categoryCode, criteria.getBrand(), null, null),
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

            // ── Bước 4: Lấy trọng số xếp hạng từ DB ──────────────────────────
            Map<String, Double> weights = categoryRepository.findWeightsByCategoryCode(categoryCode.toLowerCase());

            // ── Bước 5: Xếp hạng DSS MCDM ─────────────────────────────────────
            List<RankedProduct> baseRanked = rankingService.rank(
                    candidates, criteria, weights, request.getTopK() + 5);

            List<RankedProduct> ranked;
            boolean hasComplexNegation = shouldRerankWithLLM(request.getQueryText());

            if ((llmRerankingEnabled || hasComplexNegation) && baseRanked.size() > 1) {
                log.info("[Search] Running LLM reranking (enabled={}, hasComplexNegation={})",
                        llmRerankingEnabled, hasComplexNegation);
                try {
                    ranked = llmRerankingService.rerank(request.getQueryText(), baseRanked, request.getTopK());
                } catch (Exception e) {
                    log.warn("[Search] LLM Reranking failed, using DSS ranking: {}", e.getMessage());
                    ranked = baseRanked.stream().limit(request.getTopK()).collect(Collectors.toList());
                }
            } else {
                ranked = baseRanked.stream().limit(request.getTopK()).collect(Collectors.toList());
            }

            // ── Bước 6: Lưu SearchQuery + SearchResult vào DB ─────────────────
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

    private static final Pattern EXPLICIT_LAPTOP_CATEGORY_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}])(?:laptop|máy tính xách tay|may tinh xach tay|macbook|mac\\s*book|ultrabook|notebook|thinkpad|vivobook|zenbook|ideapad|inspiron|pavilion|aspire|legion|vostro|lap)(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern PHONE_CATEGORY_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}])(?:điện thoại|dien thoai|smartphone|di động|di dong|mobile|phone|đt|dt|iphone|samsung|galaxy|android|xiaomi|redmi|poco|oppo|vivo|realme|oneplus|honor|tecno|nokia|pixel|z\\s*fold|z\\s*flip|mah|camera\\s+phone)(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    String detectCategory(String queryText) {
        if (queryText == null || queryText.isBlank()) {
            return "laptop";
        }
        if (EXPLICIT_LAPTOP_CATEGORY_PATTERN.matcher(queryText).find()) {
            return "laptop";
        }
        if (PHONE_CATEGORY_PATTERN.matcher(queryText).find()) {
            return "phone";
        }
        return "laptop"; // mặc định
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
