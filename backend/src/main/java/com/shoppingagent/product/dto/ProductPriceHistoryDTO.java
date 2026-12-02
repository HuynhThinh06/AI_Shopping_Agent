package com.shoppingagent.product.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProductPriceHistoryDTO {
    private Long productId;
    private String productName;
    private Long currentPrice;
    private Long originalPrice;
    private Integer discountPercent;
    private LocalDateTime priceUpdatedAt;
    private Long lowestPrice;
    private Long highestPrice;
    private Long averagePrice;
    private Long previousPrice;
    private Long priceChange;
    private Double priceChangePercent;
    private Boolean isLowestInPeriod;
    private Integer days;
    private List<PriceHistoryPointDTO> points;
}
