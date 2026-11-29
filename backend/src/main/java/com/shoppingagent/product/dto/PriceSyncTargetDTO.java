package com.shoppingagent.product.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PriceSyncTargetDTO {
    private Long id;
    private String sku;
    private String name;
    private Long price;
    private Long originalPrice;
    private String productUrl;
    private LocalDateTime priceUpdatedAt;
}
