package com.shoppingagent.product.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProductOfferRequest {
    private String retailerCode;
    private String retailerName;
    private String productUrl;
    private String retailerSku;
    private Long price;
    private Long originalPrice;
    private Boolean inStock;
    private Boolean isActive;
}
