package com.shoppingagent.product.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PriceSyncItemRequest {
    private Long productId;

    @Size(max = 100, message = "SKU không được vượt quá 100 ký tự")
    private String sku;

    @NotNull(message = "Giá sản phẩm không được để trống")
    @Min(value = 1000, message = "Giá sản phẩm tối thiểu 1.000 VNĐ")
    private Long price;

    @Min(value = 0, message = "Giá niêm yết phải lớn hơn hoặc bằng 0")
    private Long originalPrice;

    @Size(max = 255, message = "Ghi chú không được vượt quá 255 ký tự")
    private String note;
}
