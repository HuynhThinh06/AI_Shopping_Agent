package com.shoppingagent.shared.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppingagent.admin.LlmRequestLogRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("GeminiClient — Kiểm thử schema động buildCriteriaSchema cho Structured Output")
class GeminiClientTest {

    @Mock
    private EntityManager entityManager;

    @Mock
    private LlmRequestLogRepository llmRequestLogRepository;

    @org.junit.jupiter.api.AfterEach
    void cleanupPendingLogs() {
        new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository).clearPendingLogs();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("buildCriteriaSchema — Sinh requiredSpecs.properties không rỗng chứa filterableAttributes và fallback keys")
    void shouldBuildNonEmptyRequiredSpecsSchemaWithAttributesAndFallbacks() {
        GeminiClient client = new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository);

        Map<String, Object> schema = client.buildCriteriaSchema(List.of("cpu", "ram", "storage", "custom_port"));

        assertThat(schema).containsEntry("type", "object");
        Map<String, Object> props = (Map<String, Object>) schema.get("properties");
        assertThat(props).containsKeys("reasoning", "categoryCode", "requiredSpecs", "weightPrice", "weightRating", "weightSpec");

        Map<String, Object> requiredSpecsSchema = (Map<String, Object>) props.get("requiredSpecs");
        assertThat(requiredSpecsSchema).containsEntry("type", "object");
        assertThat(requiredSpecsSchema).doesNotContainKey("required");

        Map<String, Object> specProps = (Map<String, Object>) requiredSpecsSchema.get("properties");
        assertThat(specProps).isNotEmpty();
        assertThat(specProps).containsKeys("cpu", "ram", "storage", "custom_port", "refresh_rate", "vga", "battery", "chipset", "camera");

        Map<String, Object> ramProp = (Map<String, Object>) specProps.get("ram");
        assertThat(ramProp).containsEntry("type", "string").containsEntry("nullable", true);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("buildCriteriaSchema — Vẫn sinh properties hợp lệ khi filterableAttributes rỗng hoặc null")
    void shouldHandleEmptyOrNullFilterableAttributesGracefully() {
        GeminiClient client = new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository);

        for (List<String> input : new List[]{Collections.emptyList(), null}) {
            Map<String, Object> schema = client.buildCriteriaSchema(input);
            Map<String, Object> props = (Map<String, Object>) schema.get("properties");
            Map<String, Object> requiredSpecsSchema = (Map<String, Object>) props.get("requiredSpecs");
            Map<String, Object> specProps = (Map<String, Object>) requiredSpecsSchema.get("properties");
            assertThat(specProps).isNotEmpty();
            assertThat(specProps).containsKeys("ram", "storage", "battery", "cpu", "vga", "refresh_rate");
        }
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
    @DisplayName("HIGH #9b: Log summarize_review và ASK_PRODUCT_AI KHÔNG bị lưu vào PENDING_QUERY_LOGS")
    void shouldNotQueueNonSearchLogsIntoPendingQueryLogs() {
        GeminiClient client = new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository);
        client.clearPendingLogs();
        when(llmRequestLogRepository.save(any(com.shoppingagent.shared.entity.LlmRequestLog.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        client.saveLog("summarize_review", "p1", "r1", "success", (short) 0, 100, 50, null);
        client.saveLog("ASK_PRODUCT_AI", "p_ask", "r_ask", "success", (short) 0, 90, 40, null);
        assertThat(client.getPendingLogsSnapshot()).isEmpty();

        client.saveLog("extract_query", "p2", "r2", "success", (short) 0, 120, 60, null);
        client.saveLog("RERANK", "p3", "r3", "success", (short) 0, 140, 70, null);
        assertThat(client.getPendingLogsSnapshot())
                .hasSize(2)
                .extracting(com.shoppingagent.shared.entity.LlmRequestLog::getRequestType)
                .containsExactly("extract_query", "RERANK");

        client.clearPendingLogs();
        assertThat(client.getPendingLogsSnapshot()).isEmpty();
    }
}
