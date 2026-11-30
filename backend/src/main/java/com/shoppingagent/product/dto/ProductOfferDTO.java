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
public class ProductOfferDTO {
    private Long id;
    private Long productId;
    private String retailerCode;
    private String retailerName;
    private String productUrl;
    private String retailerSku;
    private Long price;
    private Long originalPrice;
    private Integer discountPercent;
    private Boolean inStock;
    private Boolean isActive;
    private LocalDateTime lastSyncedAt;
    private String lastSyncNote;
    private Boolean bestPrice;
}
