package com.shoppingagent.product.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CategoryDTO {
    private Integer id;
    private String code;
    private String name;
    private String description;
    private Boolean isActive;
    private Long productCount;
    private List<CategoryAttributeDTO> attributes;
}
