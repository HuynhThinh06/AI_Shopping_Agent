package com.shoppingagent.product.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PriceHistoryPointDTO {
    private LocalDate date;
    private Long price;
    private Long originalPrice;
    private Integer discountPercent;
    private String source;
    private String note;
}
