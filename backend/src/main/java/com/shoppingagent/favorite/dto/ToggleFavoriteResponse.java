package com.shoppingagent.favorite.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ToggleFavoriteResponse {
    private Long productId;

    @JsonProperty("isFavorite")
    private boolean isFavorite;

    private String message;
}
