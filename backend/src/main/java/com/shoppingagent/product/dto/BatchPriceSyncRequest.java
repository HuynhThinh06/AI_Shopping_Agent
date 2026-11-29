package com.shoppingagent.product.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BatchPriceSyncRequest {
    @Builder.Default
    private String source = "AUTO_SYNC";

    @Builder.Default
    private Boolean allowLargeDrop = Boolean.FALSE;

    @NotEmpty(message = "Danh sách sản phẩm cập nhật giá không được trống")
    @Size(max = 500, message = "Mỗi lần đồng bộ tối đa 500 sản phẩm")
    @Valid
    private List<PriceSyncItemRequest> items;
}
