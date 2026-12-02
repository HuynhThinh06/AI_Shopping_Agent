package com.shoppingagent.search;

import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.search.dto.ExtractedCriteria;
import com.shoppingagent.search.dto.RankedProduct;
import com.shoppingagent.shared.entity.Product;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Thuật toán xếp hạng sản phẩm đa tiêu chí — Weighted Scoring.
 *
 * Công thức:
 *   Score(p) = w_rating  × Norm(avgRating)
 *            + w_price   × Norm(1/price)
 *            + w_spec    × SpecMatch(p, criteria)
 *
 * Trong đó:
 *   Norm(x) = (x - min) / (max - min)   [Min-Max normalization]
 *   SpecMatch = số spec khớp / tổng spec yêu cầu
 *
 * Trọng số lấy từ bảng ranking_weights trong DB (inject qua ProductRepository).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RankingService {

    private final ProductRepository productRepository;
    private final com.shoppingagent.product.ProductImageRepository productImageRepository;

    @Autowired(required = false)
    private com.shoppingagent.product.ProductOfferService productOfferService;

    // Trọng số mặc định (override bởi DB nếu có)
    private static final double DEFAULT_W_RATING   = 0.20;
    private static final double DEFAULT_W_PRICE    = 0.35;
    private static final double DEFAULT_W_SPEC     = 0.45;

    /**
     * @param products  Danh sách sản phẩm ứng viên (đã lọc sơ bộ)
     * @param criteria  Tiêu chí trích xuất từ LLM
     * @param weights   Trọng số theo ngành hàng {price, rating, spec_match}
     * @param topK      Số lượng kết quả trả về
     */
    public List<RankedProduct> rank(List<Product> products,
                                    ExtractedCriteria criteria,
                                    Map<String, Double> weights,
                                    int topK) {
        if (products.isEmpty()) return Collections.emptyList();

        Map<String, Double> dbWeights = weights != null ? weights : Collections.emptyMap();
        boolean hasCriteriaWeights = criteria != null
                && criteria.getWeightPrice() != null
                && criteria.getWeightRating() != null
                && criteria.getWeightSpec() != null;

        double rawRating = hasCriteriaWeights
                ? criteria.getWeightRating()
                : (criteria != null && criteria.getWeightRating() != null
                    ? criteria.getWeightRating()
                    : dbWeights.getOrDefault("rating", DEFAULT_W_RATING));
        double rawPrice = hasCriteriaWeights
                ? criteria.getWeightPrice()
                : (criteria != null && criteria.getWeightPrice() != null
                    ? criteria.getWeightPrice()
                    : dbWeights.getOrDefault("price", DEFAULT_W_PRICE));
        double rawSpec = hasCriteriaWeights
                ? criteria.getWeightSpec()
                : (criteria != null && criteria.getWeightSpec() != null
                    ? criteria.getWeightSpec()
                    : dbWeights.getOrDefault("spec_match", DEFAULT_W_SPEC));

        double totalWeight = rawRating + rawPrice + rawSpec;
        final double wRating = (totalWeight > 0 && Math.abs(totalWeight - 1.0) > 0.001) ? rawRating / totalWeight : rawRating;
        final double wPrice  = (totalWeight > 0 && Math.abs(totalWeight - 1.0) > 0.001) ? rawPrice  / totalWeight : rawPrice;
        final double wSpec   = (totalWeight > 0 && Math.abs(totalWeight - 1.0) > 0.001) ? rawSpec   / totalWeight : rawSpec;
        log.debug("[Ranking] Effective weights -> price={}, rating={}, spec={} (source={})",
                wPrice, wRating, wSpec, hasCriteriaWeights ? "query_intent" : "admin_db");

        // ── Min-Max normalization values ──────────────────────────────────────
        // Đánh giá: chỉ xét tập sản phẩm có avg_rating hợp lệ
        List<Double> validRatings = products.stream()
                .map(Product::getAvgRating)
                .filter(Objects::nonNull)
                .map(BigDecimal::doubleValue)
                .toList();

        double minRating = validRatings.stream().min(Double::compareTo).orElse(0.0);
        double maxRating = validRatings.stream().max(Double::compareTo).orElse(0.0);

        // Giá bán: chỉ xét các giá hợp lệ (> 0) để tính nghịch đảo (1/price)
        List<Double> validPrices = products.stream()
                .map(Product::getPrice)
                .filter(pr -> pr != null && pr > 0)
                .map(Long::doubleValue)
                .toList();

        double minValidPrice = validPrices.stream().min(Double::compareTo).orElse(0.0);
        double maxValidPrice = validPrices.stream().max(Double::compareTo).orElse(0.0);
        double maxInv = minValidPrice > 0 ? 1.0 / minValidPrice : 0.0;
        double minInv = maxValidPrice > 0 ? 1.0 / maxValidPrice : 0.0;

        // ── Batch load ảnh chính cho toàn bộ candidate trong đúng 1 query ────
        List<Long> productIds = products.stream().map(Product::getId).collect(Collectors.toList());
        Map<Long, String> imageMap = new HashMap<>();
        try {
            if (!productIds.isEmpty()) {
                List<com.shoppingagent.shared.entity.ProductImage> images = productImageRepository.findByProductIds(productIds);
                for (var img : images) {
                    if (img.getProduct() != null && img.getImageUrl() != null) {
                        Long pid = img.getProduct().getId();
                        if (Boolean.TRUE.equals(img.getIsPrimary()) || !imageMap.containsKey(pid)) {
                            imageMap.put(pid, img.getImageUrl());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[Ranking] Failed to batch load product images: {}", e.getMessage());
        }

        Map<Long, Integer> offerCountMap = productOfferService != null
                ? productOfferService.getActiveOfferCountMap(productIds)
                : Collections.emptyMap();

        // ── Tính score cho từng sản phẩm ─────────────────────────────────────
        List<RankedProduct> ranked = products.stream()
                .map(p -> {
                    // Điểm đánh giá (S_rating): nếu toàn bộ chưa có đánh giá -> 0.5 (trung tính); nếu thiếu riêng lẻ -> 0.0
                    double normRating;
                    if (p.getAvgRating() == null) {
                        normRating = validRatings.isEmpty() ? 0.5 : 0.0;
                    } else if (maxRating == minRating) {
                        normRating = 1.0;
                    } else {
                        normRating = normalize(p.getAvgRating().doubleValue(), minRating, maxRating);
                    }

                    // Điểm giá cả (S_price): giá thấp hơn -> điểm cao hơn (nghịch đảo 1/price)
                    double normPrice;
                    if (p.getPrice() == null || p.getPrice() <= 0 || validPrices.isEmpty()) {
                        normPrice = 0.0; // Giá không hợp lệ hoặc toàn bộ tập ứng viên không có giá hợp lệ -> 0 điểm
                    } else if (validPrices.size() <= 1 || maxInv == minInv) {
                        normPrice = 1.0; // Tất cả sản phẩm có giá hợp lệ bằng nhau -> 1.0
                    } else {
                        double invPrice = 1.0 / p.getPrice();
                        normPrice = normalize(invPrice, minInv, maxInv);
                    }

                    double specMatch = computeSpecMatch(p, criteria);

                    double score = wRating * normRating
                                 + wPrice  * normPrice
                                 + wSpec   * specMatch;

                    String primaryImageUrl = imageMap.get(p.getId());
                    Integer offerCnt = offerCountMap.get(p.getId());
                    int resolvedOfferCount = offerCnt != null ? offerCnt : (p.getProductUrl() != null && !p.getProductUrl().isBlank() ? 1 : 0);

                    return RankedProduct.builder()
                            .productId(p.getId())
                            .name(p.getName())
                            .brand(p.getBrand())
                            .price(p.getPrice())
                            .originalPrice(p.getOriginalPrice())
                            .discountPercent(p.getDiscountPercent())
                            .priceUpdatedAt(p.getPriceUpdatedAt())
                            .avgRating(p.getAvgRating())
                            .reviewCount(p.getReviewCount())
                            .productUrl(p.getProductUrl())
                            .primaryImageUrl(primaryImageUrl)
                            .offerCount(resolvedOfferCount)
                            .specs(p.getSpecs())
                            .score(Math.round(score * 10000.0) / 10000.0)
                            .specMatchScore(Math.round(specMatch * 10000.0) / 10000.0)
                            .build();
                })
                .sorted(Comparator.comparingDouble(RankedProduct::getScore).reversed())
                .limit(topK)
                .collect(Collectors.toList());

        // Gán rank position
        for (int i = 0; i < ranked.size(); i++) {
            ranked.get(i).setRankPosition(i + 1);
        }

        log.debug("[Ranking] Ranked {} products, returning top {}", products.size(), ranked.size());
        return ranked;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double normalize(double value, double min, double max) {
        if (max == min) return 1.0; // tránh chia cho 0
        return (value - min) / (max - min);
    }

    /**
     * Tính tỉ lệ spec của sản phẩm khớp với yêu cầu trong criteria.
     * So sánh đơn giản: cast về số nếu có thể, còn lại so sánh chuỗi.
     * Áp dụng hệ số phạt nếu người dùng chỉ định rõ thương hiệu nhưng sản phẩm lại khác thương hiệu.
     */
    private double computeSpecMatch(Product product, ExtractedCriteria criteria) {
        double brandMultiplier = 1.0;
        if (criteria != null && criteria.getBrand() != null && !criteria.getBrand().isBlank()) {
            String pb = product.getBrand() != null ? product.getBrand().trim().toLowerCase() : "";
            String pn = product.getName() != null ? product.getName().trim().toLowerCase() : "";
            boolean brandMatch = false;

            for (String token : criteria.getBrand().split(",")) {
                String cb = token.trim().toLowerCase();
                if (cb.isEmpty()) continue;
                if (cb.equals("macbook") || cb.equals("apple") || cb.equals("mac")) {
                    if (pb.contains("macbook") || pb.contains("apple") || pn.contains("macbook")) {
                        brandMatch = true;
                        break;
                    }
                } else if (cb.equals("iphone")) {
                    if (pb.contains("iphone") || pb.contains("apple") || pn.contains("iphone")) {
                        brandMatch = true;
                        break;
                    }
                } else if (pb.contains(cb) || pn.contains(cb)) {
                    brandMatch = true;
                    break;
                }
            }

            if (!brandMatch) {
                // Phạt nặng (giảm 80% điểm khớp cấu hình) nếu sản phẩm không đúng thương hiệu người dùng yêu cầu
                brandMultiplier = 0.2;
            }
        }

        Map<String, String> required = criteria != null ? criteria.getRequiredSpecs() : null;
        if (required == null || required.isEmpty()) return 1.0 * brandMultiplier;

        Map<String, Object> actualSpecs = product.getSpecs();
        if (actualSpecs == null) return 0.0;

        long matched = required.entrySet().stream().filter(entry -> {
            Object actual = actualSpecs.get(entry.getKey());
            if (actual == null) return false;
            return matchSpec(actual.toString(), entry.getValue());
        }).count();

        return ((double) matched / required.size()) * brandMultiplier;
    }

    /**
     * So sánh giá trị spec: hỗ trợ toán tử >=, <=, chứa chuỗi.
     * vd: actual="16", required=">=8" → true
     */
    private boolean matchSpec(String actual, String required) {
        try {
            if (required.startsWith(">=")) {
                return Double.parseDouble(actual) >= Double.parseDouble(required.substring(2));
            } else if (required.startsWith("<=")) {
                return Double.parseDouble(actual) <= Double.parseDouble(required.substring(2));
            } else if (required.startsWith(">")) {
                return Double.parseDouble(actual) > Double.parseDouble(required.substring(1));
            } else if (required.startsWith("<")) {
                return Double.parseDouble(actual) < Double.parseDouble(required.substring(1));
            } else {
                // So sánh số nếu có thể
                return Double.parseDouble(actual) >= Double.parseDouble(required);
            }
        } catch (NumberFormatException e) {
            // Fallback: so sánh chuỗi chứa nhau (case-insensitive)
            return actual.toLowerCase().contains(required.toLowerCase());
        }
    }
}
