package com.shoppingagent.shared.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppingagent.admin.LlmRequestLogRepository;
import com.shoppingagent.search.dto.ExtractedCriteria;
import com.shoppingagent.shared.entity.LlmRequestLog;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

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
    @DisplayName("isRetryableException — Không retry 4xx cấu hình/vùng, có retry 408/429/5xx và lỗi mạng")
    void shouldClassifyRetryableExceptionsCorrectly() {
        for (int nonRetryableCode : List.of(400, 401, 403, 404, 422)) {
            RestClientResponseException ex = new RestClientResponseException(
                    "Client error", nonRetryableCode, "Bad", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
            assertThat(GeminiClient.isRetryableException(ex))
                    .as("HTTP %d should not be retried", nonRetryableCode)
                    .isFalse();
        }

        for (int retryableCode : List.of(408, 429, 500, 502, 503)) {
            RestClientResponseException ex = new RestClientResponseException(
                    "Retryable error", retryableCode, "Error", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
            assertThat(GeminiClient.isRetryableException(ex))
                    .as("HTTP %d should be retried", retryableCode)
                    .isTrue();
        }

        assertThat(GeminiClient.isRetryableException(new RuntimeException("Socket timeout"))).isTrue();
    }

    @Test
    @DisplayName("buildSafeErrorSummary — Che giấu API key trong header/query param khi tóm tắt lỗi")
    void shouldRedactApiKeyInSafeErrorSummary() {
        String secretKey = "AIzaSySecretTestKey123456";
        RestClientResponseException ex = new RestClientResponseException(
                "Bad Request for https://example.com?key=" + secretKey,
                400,
                "Bad Request",
                HttpHeaders.EMPTY,
                ("Invalid request using key=" + secretKey + " and token " + secretKey).getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8
        );

        String summary = GeminiClient.buildSafeErrorSummary(ex, "gemini-3.5-flash-lite", secretKey);

        assertThat(summary)
                .startsWith("[ERROR][model=gemini-3.5-flash-lite] HTTP 400:")
                .contains("[REDACTED]")
                .doesNotContain(secretKey);
    }

    @Test
    @DisplayName("extractCriteria — Gặp HTTP 400 thất bại ngay không retry, trim config và lưu log lỗi an toàn")
    void shouldFailFastOnHttp400WithoutRetryAndPersistErrorLog() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GeminiClient client = new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository, builder.build());

        String rawKey = "  AIzaSyTestSecretKey999  ";
        ReflectionTestUtils.setField(client, "apiKey", rawKey);
        ReflectionTestUtils.setField(client, "model", "  gemini-3.5-flash-lite  ");
        ReflectionTestUtils.setField(client, "maxRetries", 2);
        ReflectionTestUtils.setField(client, "retryBackoffBaseMs", 1L);

        when(llmRequestLogRepository.save(any(LlmRequestLog.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String errorBody = """
                {
                  "error": {
                    "code": 400,
                    "message": "User location is not supported for the API use.",
                    "status": "FAILED_PRECONDITION"
                  }
                }
                """;

        server.expect(once(), requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "AIzaSyTestSecretKey999"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(errorBody));

        assertThatThrownBy(() -> client.extractCriteria("laptop apple hiệu năng cao", "laptop", List.of("ram")))
                .isInstanceOf(LlmCallException.class)
                .hasMessageContaining("1 attempt(s)")
                .hasMessageContaining("HTTP 400");

        server.verify();

        ArgumentCaptor<LlmRequestLog> logCaptor = ArgumentCaptor.forClass(LlmRequestLog.class);
        verify(llmRequestLogRepository, times(1)).save(logCaptor.capture());
        LlmRequestLog savedLog = logCaptor.getValue();
        assertThat(savedLog.getStatus()).isEqualTo("failed");
        assertThat(savedLog.getRetryCount()).isEqualTo((short) 0);
        assertThat(savedLog.getResponseText())
                .contains("HTTP 400")
                .contains("User location is not supported")
                .doesNotContain("AIzaSyTestSecretKey999");
    }

    @Test
    @DisplayName("extractCriteria — Retry khi gặp HTTP 503 và thành công ở lần thử thứ 2")
    void shouldRetryOnHttp503AndSucceedOnSecondAttempt() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ObjectMapper mapper = new ObjectMapper();
        GeminiClient client = new GeminiClient(mapper, entityManager, llmRequestLogRepository, builder.build());

        ReflectionTestUtils.setField(client, "apiKey", "test-key");
        ReflectionTestUtils.setField(client, "model", "gemini-3.5-flash-lite");
        ReflectionTestUtils.setField(client, "maxRetries", 2);
        ReflectionTestUtils.setField(client, "retryBackoffBaseMs", 1L);

        when(llmRequestLogRepository.save(any(LlmRequestLog.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String criteriaJson = """
                {
                  "reasoning": "Test",
                  "categoryCode": "laptop",
                  "brand": "MacBook",
                  "budgetMax": null,
                  "budgetMin": null,
                  "target": null,
                  "requiredSpecs": {"ram": ">=16"},
                  "weightPrice": 0.15,
                  "weightRating": 0.20,
                  "weightSpec": 0.65
                }
                """;
        String geminiEnvelope = mapper.writeValueAsString(Map.of(
                "usageMetadata", Map.of("totalTokenCount", 123),
                "candidates", List.of(Map.of(
                        "content", Map.of(
                                "parts", List.of(Map.of("text", "```json\n" + criteriaJson + "\n```"))
                        )
                ))
        ));

        server.expect(once(), requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":503,\"message\":\"Overloaded\"}}"));

        server.expect(once(), requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(geminiEnvelope, MediaType.APPLICATION_JSON));

        ExtractedCriteria result = client.extractCriteria("laptop apple hiệu năng cao", "laptop", List.of("ram"));

        server.verify();
        assertThat(result.getBrand()).isEqualTo("MacBook");
        assertThat(result.getRequiredSpecs()).containsEntry("ram", ">=16");

        ArgumentCaptor<LlmRequestLog> logCaptor = ArgumentCaptor.forClass(LlmRequestLog.class);
        verify(llmRequestLogRepository, times(1)).save(logCaptor.capture());
        LlmRequestLog savedLog = logCaptor.getValue();
        assertThat(savedLog.getStatus()).isEqualTo("retried");
        assertThat(savedLog.getRetryCount()).isEqualTo((short) 1);
        assertThat(savedLog.getTokensUsed()).isEqualTo(123);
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

    @Test
    @DisplayName("CRITICAL #5: Cấu hình HTTP timeoutSeconds >= 1s và buildTimeoutRestClient")
    void shouldConfigureTimeoutSecondsSafely() {
        GeminiClient configured = new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository, 45);
        assertThat(configured.getTimeoutSeconds()).isEqualTo(45);

        GeminiClient clamped = new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository, 0);
        assertThat(clamped.getTimeoutSeconds()).isEqualTo(1);

        assertThat(GeminiClient.buildTimeoutRestClient(30)).isNotNull();
    }

    @Test
    @DisplayName("LOW: Gemini trả về candidates rỗng (bị safety filter) -> fail fast ngay lập tức bằng LlmParseException, không retry")
    void shouldFailFastWithoutRetryWhenCandidatesEmpty() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GeminiClient client = new GeminiClient(new ObjectMapper(), entityManager, llmRequestLogRepository, builder.build());

        ReflectionTestUtils.setField(client, "apiKey", "test-key");
        ReflectionTestUtils.setField(client, "model", "gemini-3.5-flash-lite");
        ReflectionTestUtils.setField(client, "maxRetries", 2);
        ReflectionTestUtils.setField(client, "retryBackoffBaseMs", 1L);

        when(llmRequestLogRepository.save(any(LlmRequestLog.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        assertThat(GeminiClient.isRetryableException(new LlmParseException("safety-blocked", null))).isFalse();

        server.expect(once(), requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"candidates\":[]}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.extractCriteria("laptop van phong", "laptop", List.of("ram")))
                .isInstanceOf(LlmCallException.class)
                .hasMessageContaining("1 attempt(s)")
                .hasCauseInstanceOf(LlmParseException.class);

        server.verify();
        verify(llmRequestLogRepository, times(1)).save(any(LlmRequestLog.class));
    }
}
