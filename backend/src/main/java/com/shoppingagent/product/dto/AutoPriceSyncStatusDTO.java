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
public class AutoPriceSyncStatusDTO {
    private boolean enabled;
    private String cronExpression;
    private String scheduleDescription;
    private boolean running;
    private String triggerType;
    private int totalTargets;
    private int processedCount;
    private int scrapedCount;
    private int updatedCount;
    private int unchangedCount;
    private int skippedAnomalyCount;
    private int failedCount;
    private LocalDateTime lastStartedAt;
    private LocalDateTime lastFinishedAt;
    private String lastMessage;

    @Builder.Default
    private List<String> recentWarnings = new ArrayList<>();
}
