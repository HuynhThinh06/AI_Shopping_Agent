package com.shoppingagent.product.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BatchPriceSyncResultDTO {
    private int totalReceived;
    private int updatedCount;
    private int unchangedCount;
    private int skippedAnomalyCount;
    private int notFoundCount;
    private int errorCount;
    private LocalDateTime syncedAt;

    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    @Builder.Default
    private List<String> errors = new ArrayList<>();
}
