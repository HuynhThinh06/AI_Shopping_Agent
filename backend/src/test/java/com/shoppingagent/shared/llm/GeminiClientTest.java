package com.shoppingagent.shared.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppingagent.admin.LlmRequestLogRepository;
import com.shoppingagent.shared.entity.LlmRequestLog;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("GeminiClient — Kiểm thử tách Markdown Code Fence và ThreadLocal PENDING_QUERY_LOGS")
class GeminiClientTest {

    @Mock
    private EntityManager entityManager;

    @Mock
    private LlmRequestLogRepository llmRequestLogRepository;

    private GeminiClient buildClient() {
        return new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository);
    }

    @AfterEach
    void cleanup() {
        buildClient().clearPendingLogs();
    }

    @Test
    @DisplayName("HIGH #9a: Loại bỏ chính xác 3 dấu backtick (```json / ```) và giữ nguyên JSON thuần")
    void shouldStripMarkdownCodeFencesAccurately() {
        assertThat(GeminiClient.stripMarkdownCodeFence("```json\n{\"brand\": \"Dell\"}\n```"))
                .isEqualTo("{\"brand\": \"Dell\"}");
        assertThat(GeminiClient.stripMarkdownCodeFence("```\n{\"brand\": \"HP\"}\n```"))
                .isEqualTo("{\"brand\": \"HP\"}");
        assertThat(GeminiClient.stripMarkdownCodeFence("  {\"brand\": null}  "))
                .isEqualTo("{\"brand\": null}");
        assertThat(GeminiClient.stripMarkdownCodeFence(null)).isNull();
    }

    @Test
    @DisplayName("HIGH #9b: Log summarize_review KHÔNG bị lưu vào PENDING_QUERY_LOGS, chỉ extract_query/RERANK mới gắn vào SearchQuery")
    void shouldNotQueueSummarizeReviewLogsIntoPendingQueryLogs() {
        GeminiClient client = buildClient();
        client.clearPendingLogs();
        when(llmRequestLogRepository.save(any(LlmRequestLog.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        client.saveLog("summarize_review", "p1", "r1", "success", (short) 0, 100, 50, null);
        assertThat(client.getPendingLogsSnapshot()).isEmpty();

        client.saveLog("extract_query", "p2", "r2", "success", (short) 0, 120, 60, null);
        client.saveLog("RERANK", "p3", "r3", "success", (short) 0, 140, 70, null);
        assertThat(client.getPendingLogsSnapshot())
                .hasSize(2)
                .extracting(LlmRequestLog::getRequestType)
                .containsExactly("extract_query", "RERANK");

        client.clearPendingLogs();
        assertThat(client.getPendingLogsSnapshot()).isEmpty();
    }
}
