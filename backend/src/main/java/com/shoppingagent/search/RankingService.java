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
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Thuật toán xếp hạng sản phẩm đa tiêu chí — Weighted Scoring (MCDM nâng cấp).
 *
 * Công thức:
 *   Score(p) = w_rating  × Norm(BayesianRating(p))
 *            + w_price   × Norm(-ln(price))
 *            + w_spec    × SpecCapability(p, criteria)
 *
 * Trong đó:
 *   - BayesianRating(p) = (v * R + m * C) / (v + m), tránh sai lệch từ mẫu có quá ít đánh giá
 *   - Norm(-ln(price)) dùng thang log để tránh một outlier siêu rẻ bóp nghẹt toàn bộ phân khúc tầm trung
 *   - SpecCapability kết hợp tỉ lệ khớp requiredSpecs tường minh với năng lực phần cứng & đối tượng sử dụng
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
    private static final double DEFAULT_W_RATING = 0.20;
    private static final double DEFAULT_W_PRICE  = 0.35;
    private static final double DEFAULT_W_SPEC   = 0.45;

    // Tham số Bayesian Smoothing cho điểm đánh giá
    private static final double BAYESIAN_PRIOR_M = 10.0;
    private static final double UNCOUNTED_RATING_VOTES = 5.0;
    private static final double DEFAULT_POOL_RATING = 4.0;

    // Pattern chặt chẽ cho chip Apple A-Series / M-Series (tránh nhận nhầm OPPO A18, Galaxy A16/A17, Vivobook M1502/M3504)
    private static final Pattern APPLE_PHONE_A_TOP_PATTERN = Pattern.compile(
            "(?<![a-z0-9])(?:apple\\s+)?a1[89](?:\\s*(?:pro|bionic))?(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern APPLE_PHONE_A_HIGH_PATTERN = Pattern.compile(
            "(?<![a-z0-9])(?:apple\\s+)?a1[67](?:\\s*(?:pro|bionic))?(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern APPLE_LAPTOP_M_TOP_PATTERN = Pattern.compile(
            "(?<![a-z0-9])(?:apple\\s+)?m[3-5]\\s+(?:pro|max|ultra)(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern APPLE_LAPTOP_M_HIGH_PATTERN = Pattern.compile(
            "(?<![a-z0-9])(?:apple\\s+)?m[3-5](?![a-z0-9])",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern APPLE_LAPTOP_M_BASE_PATTERN = Pattern.compile(
            "(?<![a-z0-9])(?:apple\\s+)?(?:m[12]|a18\\s*pro)(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE
    );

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
        if (products == null || products.isEmpty() || topK <= 0) return Collections.emptyList();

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

        boolean hasAnyCriteriaWeight = criteria != null && (criteria.getWeightPrice() != null
                || criteria.getWeightRating() != null || criteria.getWeightSpec() != null);
        String targetCode = (criteria != null && criteria.getTarget() != null)
                ? criteria.getTarget().trim().toLowerCase(Locale.ROOT)
                : "";
        if (!hasAnyCriteriaWeight && !targetCode.isEmpty()) {
            switch (targetCode) {
                case "gamer", "gaming", "developer", "it", "designer", "photography", "camera", "creator", "heavy_user" -> {
                    rawSpec += 0.10;
                    rawPrice = Math.max(0.05, rawPrice - 0.08);
                    rawRating = Math.max(0.05, rawRating - 0.02);
                }
                case "student", "light_user" -> {
                    rawPrice += 0.08;
                    rawRating += 0.04;
                    rawSpec = Math.max(0.10, rawSpec - 0.12);
                }
                case "elderly" -> {
                    rawRating += 0.05;
                    rawPrice += 0.03;
                    rawSpec = Math.max(0.25, rawSpec - 0.08);
                }
                case "basic", "feature_phone" -> {
                    rawPrice += 0.08;
                    rawRating += 0.04;
                    rawSpec = Math.max(0.10, rawSpec - 0.12);
                }
                default -> { }
            }
        }

        double totalWeight = rawRating + rawPrice + rawSpec;
        final double wRating = (totalWeight > 0 && Math.abs(totalWeight - 1.0) > 0.001) ? rawRating / totalWeight : rawRating;
        final double wPrice  = (totalWeight > 0 && Math.abs(totalWeight - 1.0) > 0.001) ? rawPrice  / totalWeight : rawPrice;
        final double wSpec   = (totalWeight > 0 && Math.abs(totalWeight - 1.0) > 0.001) ? rawSpec   / totalWeight : rawSpec;
        log.debug("[Ranking] Effective weights -> price={}, rating={}, spec={} (source={})",
                wPrice, wRating, wSpec, hasCriteriaWeights ? "query_intent" : "admin_db");

        // ── Bayesian Average & Min-Max cho điểm đánh giá ──────────────────────
        List<Double> validRatings = products.stream()
                .map(Product::getAvgRating)
                .filter(Objects::nonNull)
                .map(BigDecimal::doubleValue)
                .toList();

        double poolMeanRating = validRatings.isEmpty()
                ? DEFAULT_POOL_RATING
                : validRatings.stream().mapToDouble(Double::doubleValue).average().orElse(DEFAULT_POOL_RATING);

        double[] bayesRatings = new double[products.size()];
        double minBayes = Double.POSITIVE_INFINITY;
        double maxBayes = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < products.size(); i++) {
            Product p = products.get(i);
            if (p.getAvgRating() != null) {
                double v = (p.getReviewCount() != null && p.getReviewCount() > 0)
                        ? p.getReviewCount().doubleValue()
                        : UNCOUNTED_RATING_VOTES;
                double r = p.getAvgRating().doubleValue();
                double bayes = (v * r + BAYESIAN_PRIOR_M * poolMeanRating) / (v + BAYESIAN_PRIOR_M);
                bayesRatings[i] = bayes;
                if (bayes < minBayes) minBayes = bayes;
                if (bayes > maxBayes) maxBayes = bayes;
            } else {
                bayesRatings[i] = Double.NaN;
            }
        }

        // ── Log-scale Min-Max cho giá bán ─────────────────────────────────────
        List<Double> validPrices = products.stream()
                .map(Product::getPrice)
                .filter(pr -> pr != null && pr > 0)
                .map(Long::doubleValue)
                .toList();

        double minValidPrice = validPrices.stream().min(Double::compareTo).orElse(0.0);
        double maxValidPrice = validPrices.stream().max(Double::compareTo).orElse(0.0);
        double minLogPrice = minValidPrice > 0 ? Math.log(minValidPrice) : 0.0;
        double maxLogPrice = maxValidPrice > 0 ? Math.log(maxValidPrice) : 0.0;

        // ── Batch load ảnh chính cho toàn bộ candidate trong đúng 1 query ────
        List<Long> productIds = products.stream()
                .map(Product::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        Map<Long, String> imageMap = new HashMap<>();
        try {
            if (productImageRepository != null && !productIds.isEmpty()) {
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
        List<RankedProduct> ranked = new ArrayList<>(products.size());
        for (int i = 0; i < products.size(); i++) {
            Product p = products.get(i);

            // Điểm đánh giá (S_rating) đã hiệu chỉnh Bayesian
            double normRating;
            if (p.getAvgRating() == null || Double.isNaN(bayesRatings[i])) {
                normRating = validRatings.isEmpty() ? 0.5 : 0.0;
            } else if (Math.abs(maxBayes - minBayes) < 1e-9) {
                normRating = 1.0;
            } else {
                normRating = clamp01(normalize(bayesRatings[i], minBayes, maxBayes));
            }

            // Điểm giá cả (S_price): nếu có targetBudget ("tầm X triệu") dùng Gaussian log-proximity; ngược lại dùng log-scale giảm dần
            Long targetBudget = criteria != null ? criteria.getTargetBudget() : null;
            double normPrice;
            if (p.getPrice() == null || p.getPrice() <= 0 || validPrices.isEmpty()) {
                normPrice = 0.0;
            } else if (targetBudget != null && targetBudget > 0) {
                double logRatio = Math.log(p.getPrice().doubleValue() / targetBudget.doubleValue());
                normPrice = clamp01(Math.exp(-Math.pow(logRatio / 0.35, 2.0)));
            } else if (validPrices.size() <= 1 || Math.abs(maxLogPrice - minLogPrice) < 1e-9) {
                normPrice = 1.0;
            } else {
                double logPrice = Math.log(p.getPrice().doubleValue());
                normPrice = clamp01((maxLogPrice - logPrice) / (maxLogPrice - minLogPrice));
            }

            // Tránh máy cục gạch ăn trọn điểm "giá hời" khi khách hàng đang tìm smartphone
            boolean explicitBudgetUnder2M = criteria != null && criteria.getBudgetMax() != null
                    && criteria.getBudgetMax() <= 2_000_000L;
            boolean basicTarget = "basic".equals(targetCode) || "feature_phone".equals(targetCode);
            if (DeviceClassificationHelper.isPhoneProduct(p, criteria)
                    && DeviceClassificationHelper.isFeaturePhone(p)
                    && !basicTarget
                    && !explicitBudgetUnder2M) {
                normPrice *= 0.25;
            }

            double brandMultiplier = computeBrandMultiplier(p, criteria);
            double qualityFit = computeHardwareAndPersonaScore(p, criteria);
            Map<String, String> required = criteria != null ? criteria.getRequiredSpecs() : null;

            double specMatchScore;
            double effectiveSpecScore;
            if (required == null || required.isEmpty()) {
                specMatchScore = qualityFit * brandMultiplier;
                effectiveSpecScore = specMatchScore;
            } else {
                double explicitMatch = computeExplicitSpecMatch(p, required);
                specMatchScore = explicitMatch * brandMultiplier;
                effectiveSpecScore = explicitMatch * (0.25 + 0.75 * qualityFit) * brandMultiplier;
            }

            double score = wRating * normRating
                         + wPrice  * normPrice
                         + wSpec   * effectiveSpecScore;

            String primaryImageUrl = imageMap.get(p.getId());
            Integer offerCnt = offerCountMap.get(p.getId());
            int resolvedOfferCount = offerCnt != null
                    ? offerCnt
                    : (p.getProductUrl() != null && !p.getProductUrl().isBlank() ? 1 : 0);

            ranked.add(RankedProduct.builder()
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
                    .score(round4(score))
                    .specMatchScore(round4(specMatchScore))
                    .effectiveSpecScore(round4(effectiveSpecScore))
                    .priceScore(round4(normPrice))
                    .ratingScore(round4(normRating))
                    .build());
        }

        ranked = ranked.stream()
                .sorted(Comparator.comparingDouble(RankedProduct::getScore).reversed())
                .limit(topK)
                .collect(Collectors.toList());

        for (int i = 0; i < ranked.size(); i++) {
            ranked.get(i).setRankPosition(i + 1);
        }

        log.debug("[Ranking] Ranked {} products, returning top {}", products.size(), ranked.size());
        return ranked;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double normalize(double value, double min, double max) {
        if (max == min) return 1.0;
        return (value - min) / (max - min);
    }

    private static double clamp01(double val) {
        return Math.max(0.0, Math.min(1.0, val));
    }

    private static double round4(double val) {
        return Math.round(val * 10000.0) / 10000.0;
    }

    private double computeBrandMultiplier(Product product, ExtractedCriteria criteria) {
        if (criteria == null || criteria.getBrand() == null || criteria.getBrand().isBlank()) {
            return 1.0;
        }
        String pb = product.getBrand() != null ? product.getBrand().trim().toLowerCase(Locale.ROOT) : "";
        String pn = product.getName() != null ? product.getName().trim().toLowerCase(Locale.ROOT) : "";

        for (String token : criteria.getBrand().split(",")) {
            String cb = token.trim().toLowerCase(Locale.ROOT);
            if (cb.isEmpty()) continue;
            if (cb.equals("macbook") || cb.equals("apple") || cb.equals("mac")) {
                if (pb.contains("macbook") || pb.contains("apple") || pn.contains("macbook")) {
                    return 1.0;
                }
            } else if (cb.equals("iphone")) {
                if (pb.contains("iphone") || pb.contains("apple") || pn.contains("iphone")) {
                    return 1.0;
                }
            } else if (pb.contains(cb) || pn.contains(cb)) {
                return 1.0;
            }
        }
        // Phạt nặng (giảm 80% điểm khớp cấu hình) nếu sản phẩm không đúng thương hiệu người dùng yêu cầu
        return 0.2;
    }

    private double computeExplicitSpecMatch(Product product, Map<String, String> required) {
        if (required == null || required.isEmpty()) return 1.0;
        Map<String, Object> actualSpecs = product.getSpecs();
        if (actualSpecs == null) return 0.0;

        long matched = required.entrySet().stream().filter(entry -> {
            Object actual = DeviceClassificationHelper.getSpecObject(actualSpecs, entry.getKey());
            if (actual == null) return false;
            return matchSpec(actual.toString(), entry.getValue());
        }).count();

        return (double) matched / required.size();
    }

    double computeHardwareAndPersonaScore(Product product, ExtractedCriteria criteria) {
        String target = (criteria != null && criteria.getTarget() != null)
                ? criteria.getTarget().trim().toLowerCase(Locale.ROOT)
                : "";
        boolean isPhone = DeviceClassificationHelper.isPhoneProduct(product, criteria);
        return isPhone
                ? computePhoneCapabilityScore(product, criteria, target)
                : computeLaptopCapabilityScore(product, target);
    }

    private double computePhoneCapabilityScore(Product product, ExtractedCriteria criteria, String target) {
        if (DeviceClassificationHelper.isFeaturePhone(product)) {
            if ("basic".equals(target) || "feature_phone".equals(target)) {
                Map<String, Object> fpSpecs = product.getSpecs();
                Double bat = DeviceClassificationHelper.parseDoubleSpec(fpSpecs, "battery");
                Double scr = DeviceClassificationHelper.parseDoubleSpec(fpSpecs, "screen_size");
                double batNorm = bat != null ? clamp01(bat / 1800.0) : 0.60;
                double scrNorm = scr != null ? clamp01(scr / 2.4) : 0.65;
                return 0.70 + 0.15 * batNorm + 0.10 * scrNorm;
            }
            return 0.10;
        }

        Map<String, Object> specs = product.getSpecs();
        String os = DeviceClassificationHelper.getStringSpec(specs, "os").toLowerCase(Locale.ROOT);
        String brand = product.getBrand() != null ? product.getBrand().toLowerCase(Locale.ROOT) : "";
        String name = product.getName() != null ? product.getName().toLowerCase(Locale.ROOT) : "";
        String chipSpec = DeviceClassificationHelper.getStringSpec(specs, "chipset", "cpu").toLowerCase(Locale.ROOT);
        String chip = (chipSpec + " " + name).toLowerCase(Locale.ROOT);
        boolean isIos = os.contains("ios") || brand.contains("iphone") || name.contains("iphone");
        boolean isApplePhone = isIos || brand.contains("apple") || chipSpec.contains("apple") || chipSpec.contains("bionic");

        // RAM
        Double ram = DeviceClassificationHelper.parseDoubleSpec(specs, "ram");
        double ramScore;
        if (ram != null) {
            ramScore = ram >= 16 ? 1.00 : ram >= 12 ? 0.90 : ram >= 8 ? 0.78 : ram >= 6 ? 0.60 : ram >= 4 ? 0.35 : 0.20;
        } else if (isIos) {
            ramScore = chip.contains("pro") ? 0.88 : 0.80;
        } else {
            ramScore = 0.30;
        }

        // Storage
        Double storage = DeviceClassificationHelper.parseDoubleSpec(specs, "storage");
        double storageScore;
        if (storage != null) {
            storageScore = storage >= 512 ? 1.00 : storage >= 256 ? 0.88 : storage >= 128 ? 0.70 : storage >= 64 ? 0.40 : 0.20;
        } else {
            storageScore = 0.25;
        }

        // Chipset tier (giãn khoảng cách phân tầng rõ rệt cho gaming & flagship; chống nhận nhầm A-series Android)
        double chipScore;
        if ((isApplePhone && APPLE_PHONE_A_TOP_PATTERN.matcher(chip).find())
                || containsAny(chip, "snapdragon 8 elite", "snapdragon 8 gen",
                        "dimensity 9500", "dimensity 9400", "dimensity 9300", "dimensity 9200",
                        "exynos 2600", "exynos 2500", "exynos 2400")) {
            chipScore = 1.00;
        } else if ((isApplePhone && APPLE_PHONE_A_HIGH_PATTERN.matcher(chip).find())
                || containsAny(chip, "snapdragon 8s", "dimensity 8", "exynos 1580")) {
            chipScore = 0.86;
        } else if (containsAny(chip, "snapdragon 7", "dimensity 7400", "dimensity 7300",
                "dimensity 7200", "dimensity 7100", "dimensity 7025", "exynos 1480")) {
            chipScore = 0.74;
        } else if (containsAny(chip, "snapdragon 6", "dimensity 6", "dimensity 7",
                "exynos 1380", "exynos 1330", "helio g200", "helio g100", "helio g99")) {
            chipScore = 0.56;
        } else if (containsAny(chip, "helio g", "snapdragon 4", "unisoc t7", "unisoc t6", "exynos 1280")) {
            chipScore = 0.34;
        } else if (containsAny(chip, "unisoc t1", "unisoc ums", "sc9863")) {
            chipScore = 0.15;
        } else {
            chipScore = 0.45;
        }

        // Battery + Charging
        Double battery = DeviceClassificationHelper.parseDoubleSpec(specs, "battery");
        double batScore;
        if (battery != null) {
            batScore = battery >= 6500 ? 1.00
                    : battery >= 5500 ? 0.90
                    : battery >= 5000 ? 0.82
                    : battery >= 4500 ? 0.72
                    : battery >= 4000 ? 0.62
                    : battery >= 3000 ? 0.45 : 0.15;
            if (isIos && battery >= 3300) {
                batScore = Math.min(0.95, batScore + 0.15);
            }
        } else {
            batScore = 0.50;
        }

        Double charging = DeviceClassificationHelper.parseDoubleSpec(specs, "charging");
        if (charging != null) {
            double chgScore = charging >= 65 ? 1.00
                    : charging >= 40 ? 0.85
                    : charging >= 25 ? 0.70
                    : charging >= 18 ? 0.55 : 0.35;
            batScore = 0.68 * batScore + 0.32 * chgScore;
        }

        // Display (nhận biết yêu cầu màn hình nhỏ gọn vs màn hình lớn)
        Double hz = DeviceClassificationHelper.parseDoubleSpec(specs, "refresh_rate");
        double hzScore;
        if (hz != null) {
            hzScore = hz >= 144 ? 1.00 : hz >= 120 ? 0.92 : hz >= 90 ? 0.75 : (isIos ? 0.68 : 0.52);
        } else {
            hzScore = isIos ? 0.68 : 0.52;
        }

        String reqScreen = criteria != null && criteria.getRequiredSpecs() != null
                ? criteria.getRequiredSpecs().get("screen_size")
                : null;
        boolean compactRequested = reqScreen != null
                && (reqScreen.trim().startsWith("<=") || reqScreen.trim().startsWith("<"));

        Double screenSize = DeviceClassificationHelper.parseDoubleSpec(specs, "screen_size");
        double scrScore;
        if (screenSize != null) {
            if (compactRequested) {
                scrScore = (screenSize >= 5.5 && screenSize <= 6.35) ? 1.00
                        : screenSize <= 6.6 ? 0.65 : 0.35;
            } else if ("elderly".equals(target) || "entertainment".equals(target)) {
                scrScore = screenSize >= 6.75 ? 1.00
                        : screenSize >= 6.6 ? 0.88
                        : screenSize >= 6.3 ? 0.65 : 0.40;
            } else {
                scrScore = (screenSize >= 6.0 && screenSize <= 7.0) ? 0.95
                        : screenSize > 7.0 ? 0.85
                        : screenSize >= 5.5 ? 0.75 : 0.15;
            }
        } else {
            scrScore = 0.60;
        }
        double displayScore = 0.55 * hzScore + 0.45 * scrScore;

        // Rear & Front Camera
        Double cam = DeviceClassificationHelper.parseDoubleSpec(specs, "camera", "rear_camera");
        double cameraScore;
        if (cam != null) {
            cameraScore = (cam >= 108 || (isIos && cam >= 48)) ? 0.95
                    : cam >= 48 ? 0.82
                    : cam >= 32 ? 0.65
                    : cam >= 12 ? 0.45 : 0.25;
        } else {
            cameraScore = 0.15;
        }

        Double frontCam = DeviceClassificationHelper.parseDoubleSpec(specs, "front_camera");
        double frontCamScore = frontCam == null ? 0.50
                : frontCam >= 20 ? 0.95 : frontCam >= 12 ? 0.80 : frontCam >= 8 ? 0.60 : 0.40;
        double socialCamScore = 0.55 * cameraScore + 0.45 * frontCamScore;

        // Build material
        String material = DeviceClassificationHelper.getStringSpec(specs, "material").toLowerCase(Locale.ROOT);
        boolean hasMetal = containsAny(material, "titan", "nhôm", "kim loại", "aluminum");
        boolean hasGlass = containsAny(material, "kính", "glass");
        double buildScore;
        if (hasMetal && hasGlass) {
            buildScore = 0.95;
        } else if (hasMetal || hasGlass) {
            buildScore = 0.82;
        } else if (containsAny(material, "da", "vải", "leather")) {
            buildScore = 0.70;
        } else {
            buildScore = 0.52;
        }

        return switch (target) {
            case "office" -> 0.22 * ramScore + 0.16 * storageScore + 0.22 * chipScore
                    + 0.20 * batScore + 0.10 * displayScore + 0.10 * buildScore;
            case "business" -> 0.20 * ramScore + 0.14 * storageScore + 0.22 * chipScore
                    + 0.20 * batScore + 0.10 * displayScore + 0.14 * buildScore;
            case "elderly" -> 0.32 * batScore + 0.30 * scrScore + 0.14 * displayScore
                    + 0.12 * ramScore + 0.12 * storageScore;
            case "heavy_user" -> 0.38 * batScore + 0.22 * ramScore + 0.20 * chipScore
                    + 0.10 * storageScore + 0.10 * displayScore;
            case "light_user" -> 0.35 * batScore + 0.20 * displayScore + 0.18 * ramScore
                    + 0.15 * storageScore + 0.12 * chipScore;
            case "entertainment" -> 0.36 * displayScore + 0.28 * batScore + 0.14 * storageScore
                    + 0.12 * chipScore + 0.10 * ramScore;
            case "social" -> 0.26 * displayScore + 0.26 * batScore + 0.18 * socialCamScore
                    + 0.15 * storageScore + 0.15 * ramScore;
            case "gamer", "gaming" -> 0.40 * chipScore + 0.25 * ramScore + 0.20 * displayScore
                    + 0.15 * batScore;
            case "photography", "camera", "creator" -> 0.40 * cameraScore + 0.18 * chipScore
                    + 0.18 * storageScore + 0.12 * displayScore + 0.12 * batScore;
            case "student" -> 0.25 * batScore + 0.22 * ramScore + 0.20 * storageScore
                    + 0.18 * chipScore + 0.15 * displayScore;
            default -> 0.22 * chipScore + 0.20 * ramScore + 0.16 * storageScore
                    + 0.18 * batScore + 0.12 * displayScore + 0.12 * cameraScore;
        };
    }

    private double computeLaptopCapabilityScore(Product product, String target) {
        Map<String, Object> specs = product.getSpecs();
        String brand = product.getBrand() != null ? product.getBrand().toLowerCase(Locale.ROOT) : "";
        String name = product.getName() != null ? product.getName().toLowerCase(Locale.ROOT) : "";
        String cpuSpec = DeviceClassificationHelper.getStringSpec(specs, "cpu").toLowerCase(Locale.ROOT);
        String cpu = (cpuSpec + " " + name).toLowerCase(Locale.ROOT);
        String vga = (DeviceClassificationHelper.getStringSpec(specs, "vga", "gpu") + " " + name).toLowerCase(Locale.ROOT);
        boolean isAppleLaptop = brand.contains("apple") || brand.contains("mac")
                || name.contains("macbook") || cpuSpec.contains("apple");

        Double ram = DeviceClassificationHelper.parseDoubleSpec(specs, "ram");
        double ramScore = ram == null ? 0.45
                : ram >= 32 ? 1.00 : ram >= 24 ? 0.92 : ram >= 16 ? 0.82 : ram >= 12 ? 0.65 : ram >= 8 ? 0.48 : 0.25;

        Double storage = DeviceClassificationHelper.parseDoubleSpec(specs, "storage");
        double storageScore = storage == null ? 0.50
                : storage >= 1024 ? 1.00 : storage >= 512 ? 0.80 : storage >= 256 ? 0.55 : 0.30;

        double cpuScore;
        if ((isAppleLaptop && APPLE_LAPTOP_M_TOP_PATTERN.matcher(cpu).find())
                || containsAny(cpu, "ultra 9", "i9", "ryzen 9", "ryzen ai 9")) {
            cpuScore = 1.00;
        } else if ((isAppleLaptop && APPLE_LAPTOP_M_HIGH_PATTERN.matcher(cpu).find())
                || containsAny(cpu, "ultra 7", "core 7", "i7", "ryzen 7", "ryzen ai 7", "x elite")) {
            cpuScore = 0.88;
        } else if ((isAppleLaptop && APPLE_LAPTOP_M_BASE_PATTERN.matcher(cpu).find())
                || containsAny(cpu, "ultra 5", "core 5", "i5", "ryzen 5", "ryzen ai 5", "snapdragon x")) {
            cpuScore = 0.72;
        } else if (containsAny(cpu, "core 3", "i3", "ryzen 3")) {
            cpuScore = 0.48;
        } else {
            cpuScore = 0.55;
        }

        Double weight = DeviceClassificationHelper.parseDoubleSpec(specs, "weight");
        double weightScore = weight == null ? 0.60
                : weight <= 1.3 ? 1.00 : weight <= 1.5 ? 0.88 : weight <= 1.7 ? 0.72 : weight <= 2.0 ? 0.52 : 0.30;

        Double battery = DeviceClassificationHelper.parseDoubleSpec(specs, "battery");
        double batScore = battery == null ? 0.60
                : battery >= 70 ? 1.00 : battery >= 55 ? 0.85 : battery >= 45 ? 0.70 : 0.50;
        if (isAppleLaptop || containsAny(cpuSpec, "apple m", "snapdragon")) {
            batScore = Math.min(1.0, batScore + 0.18);
        }

        double gpuScore;
        if (vga.contains("rtx 50")) {
            gpuScore = 1.00;
        } else if (vga.contains("rtx 40")) {
            gpuScore = 0.88;
        } else if (vga.contains("rtx 30")) {
            gpuScore = 0.75;
        } else if (containsAny(vga, "rtx", "gtx", "radeon rx")) {
            gpuScore = 0.68;
        } else if (containsAny(vga, "arc", "iris", "radeon 8", "radeon 660", "nhân gpu")) {
            gpuScore = 0.55;
        } else {
            gpuScore = 0.40;
        }

        Double hz = DeviceClassificationHelper.parseDoubleSpec(specs, "refresh_rate");
        Double screenSize = DeviceClassificationHelper.parseDoubleSpec(specs, "screen_size");
        double displayScore = hz == null ? 0.55
                : hz >= 144 ? 1.00 : hz >= 120 ? 0.88 : hz >= 90 ? 0.75 : 0.55;
        if (name.contains("oled")) {
            displayScore = Math.min(1.0, displayScore + 0.12);
        }
        if ("elderly".equals(target) && screenSize != null && screenSize >= 15.3) {
            displayScore = Math.min(1.0, displayScore + 0.15);
        }

        return switch (target) {
            case "office", "business" -> 0.25 * weightScore + 0.22 * batScore + 0.20 * ramScore
                    + 0.18 * cpuScore + 0.15 * storageScore;
            case "developer", "it" -> 0.30 * ramScore + 0.30 * cpuScore + 0.18 * storageScore
                    + 0.12 * batScore + 0.10 * weightScore;
            case "gamer", "gaming" -> 0.42 * gpuScore + 0.23 * cpuScore + 0.18 * displayScore
                    + 0.12 * ramScore + 0.05 * storageScore;
            case "designer", "creator" -> 0.25 * gpuScore + 0.25 * cpuScore + 0.22 * ramScore
                    + 0.18 * displayScore + 0.10 * storageScore;
            case "entertainment" -> 0.35 * displayScore + 0.25 * batScore + 0.15 * storageScore
                    + 0.15 * ramScore + 0.10 * cpuScore;
            case "heavy_user" -> 0.28 * batScore + 0.25 * ramScore + 0.25 * cpuScore
                    + 0.12 * storageScore + 0.10 * weightScore;
            case "light_user", "social", "elderly" -> 0.26 * displayScore + 0.25 * batScore
                    + 0.20 * weightScore + 0.15 * ramScore + 0.14 * storageScore;
            case "student" -> 0.22 * batScore + 0.20 * weightScore + 0.22 * ramScore
                    + 0.20 * cpuScore + 0.16 * storageScore;
            default -> 0.25 * cpuScore + 0.25 * ramScore + 0.15 * storageScore
                    + 0.15 * batScore + 0.10 * gpuScore + 0.10 * displayScore;
        };
    }

    private static boolean containsAny(String text, String... keywords) {
        if (text == null || text.isEmpty()) return false;
        for (String kw : keywords) {
            if (text.contains(kw)) return true;
        }
        return false;
    }

    /**
     * So sánh giá trị spec: hỗ trợ toán tử >=, <=, chứa chuỗi.
     * vd: actual="16", required=">=8" → true
     */
    private boolean matchSpec(String actual, String required) {
        String req = required.trim();
        Double actualNum = null;
        try {
            actualNum = Double.parseDouble(actual.trim());
        } catch (NumberFormatException ignored) {
            actualNum = DeviceClassificationHelper.parseFirstDouble(actual);
        }

        try {
            if (req.startsWith(">=")) {
                return actualNum != null && actualNum >= Double.parseDouble(req.substring(2).trim());
            } else if (req.startsWith("<=")) {
                return actualNum != null && actualNum <= Double.parseDouble(req.substring(2).trim());
            } else if (req.startsWith(">")) {
                return actualNum != null && actualNum > Double.parseDouble(req.substring(1).trim());
            } else if (req.startsWith("<")) {
                return actualNum != null && actualNum < Double.parseDouble(req.substring(1).trim());
            } else {
                return actualNum != null && actualNum >= Double.parseDouble(req);
            }
        } catch (NumberFormatException e) {
            // Fallback: so sánh chuỗi chứa nhau (case-insensitive)
            return actual.toLowerCase(Locale.ROOT).contains(req.toLowerCase(Locale.ROOT));
        }
    }
}
