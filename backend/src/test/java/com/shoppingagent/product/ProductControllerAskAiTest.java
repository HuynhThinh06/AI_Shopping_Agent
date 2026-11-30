package com.shoppingagent.product;

import com.shoppingagent.product.dto.AskAiRequest;
import com.shoppingagent.product.dto.AskAiResponse;
import com.shoppingagent.product.dto.ProductDetailDTO;
import com.shoppingagent.shared.llm.LlmClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProductController — Kiểm thử endpoint Hỏi AI thực tế (/products/{id}/ask-ai)")
class ProductControllerAskAiTest {

    @Mock
    private ProductService productService;

    @Mock
    private PriceHistoryService priceHistoryService;

    @Mock
    private LlmClient llmClient;

    @InjectMocks
    private ProductController productController;

    @Test
    @DisplayName("Trả về phản hồi từ Gemini khi LlmClient thành công")
    void shouldReturnGeminiAnswerWhenLlmSucceeds() {
        ReflectionTestUtils.setField(productController, "llmClient", llmClient);

        ProductDetailDTO phone = ProductDetailDTO.builder()
                .id(162L)
                .name("Samsung Galaxy A55 5G")
                .categoryCode("phone")
                .price(9_990_000L)
                .avgRating(BigDecimal.valueOf(4.6))
                .reviewCount(12)
                .specs(Map.of("chipset", "Exynos 1480", "ram", 8, "battery", 5000))
                .build();
        when(productService.getById(162L, false)).thenReturn(phone);
        when(llmClient.answerProductQuestion(anyString(), anyString(), any(), anyString(), any(), any(), anyString()))
                .thenReturn("Máy có viên pin 5000 mAh và chip Exynos 1480 tối ưu tiết kiệm năng lượng cho cả ngày.");

        ResponseEntity<AskAiResponse> resp = productController.askAiAboutProduct(
                162L,
                new AskAiRequest("Pin máy này dùng có lâu không?"),
                null
        );

        assertThat(resp.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getSource()).isEqualTo("gemini");
        assertThat(resp.getBody().getAnswer()).contains("5000 mAh");
    }

    @Test
    @DisplayName("Fallback theo đúng ngành hàng phone (chụp ảnh / pin) khi LlmClient gặp sự cố")
    void shouldReturnCategoryAwarePhoneFallbackWhenLlmFails() {
        ReflectionTestUtils.setField(productController, "llmClient", llmClient);

        ProductDetailDTO phone = ProductDetailDTO.builder()
                .id(200L)
                .name("iPhone 16 Pro Max")
                .categoryCode("phone")
                .price(34_990_000L)
                .reviewCount(0)
                .specs(Map.of("chipset", "Apple A18 Pro", "rear_camera", "48 MP", "battery", 4685))
                .build();
        when(productService.getById(200L, false)).thenReturn(phone);
        when(llmClient.answerProductQuestion(anyString(), anyString(), any(), anyString(), any(), any(), anyString()))
                .thenThrow(new RuntimeException("Gemini API quota exceeded"));

        ResponseEntity<AskAiResponse> resp = productController.askAiAboutProduct(
                200L,
                new AskAiRequest("Camera máy này chụp ảnh có ổn không?"),
                null
        );

        assertThat(resp.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getSource()).isEqualTo("fallback");
        assertThat(resp.getBody().getAnswer()).contains("48 MP");
        assertThat(resp.getBody().getAnswer()).contains("Apple A18 Pro");
        assertThat(resp.getBody().getAnswer()).doesNotContain("code web");
    }
}
