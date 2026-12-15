package com.shoppingagent.search.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

/** Một sản phẩm trong danh sách kết quả xếp hạng */
@Data
@Builder
public class RankedProduct {

    private Long productId;
    private String name;
    private String brand;
    private Long price;
    private Long originalPrice;
    private Integer discountPercent;
    private LocalDateTime priceUpdatedAt;
    private BigDecimal avgRating;
    private Integer reviewCount;
    private String productUrl;
    private String primaryImageUrl;
    private Integer offerCount;
    private Map<String, Object> specs;

    /** Điểm tổng hợp Weighted Score [0.0 – 1.0] */
    private Double score;

    /** Điểm SpecMatch riêng [0.0 – 1.0] */
    private Double specMatchScore;

    /** Điểm SpecCapability hiệu chỉnh theo năng lực phần cứng & persona [0.0 – 1.0] */
    private Double effectiveSpecScore;

    /** Điểm chuẩn hóa giá [0.0 – 1.0] (Log-scale) */
    private Double priceScore;

    /** Điểm chuẩn hóa đánh giá [0.0 – 1.0] (Bayesian-smoothed) */
    private Double ratingScore;

    /** Hạng trong danh sách kết quả (1 = tốt nhất) */
    private Integer rankPosition;

    /** Giải thích ngắn gọn về lý do phù hợp (từ LLM Reranking nếu có) */
    private String reasoning;

    @com.fasterxml.jackson.annotation.JsonProperty("productName")
    public String getProductName() {
        return name;
    }
}
