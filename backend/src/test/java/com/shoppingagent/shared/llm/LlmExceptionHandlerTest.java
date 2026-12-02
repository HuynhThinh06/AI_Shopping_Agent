package com.shoppingagent.shared.llm;

import com.shoppingagent.shared.config.GlobalExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.ControllerAdviceBean;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("LlmExceptionHandler — Kiểm thử thứ tự ưu tiên @Order trước GlobalExceptionHandler")
class LlmExceptionHandlerTest {

    @RestController
    static class DummyController {
        @GetMapping("/test/llm-call-error")
        public String throwLlmCall() {
            throw new LlmCallException("Gemini API unreachable", new RuntimeException("502"));
        }

        @GetMapping("/test/llm-parse-error")
        public String throwLlmParse() {
            throw new LlmParseException("Malformed JSON", new RuntimeException("parse"));
        }

        @GetMapping("/test/generic-error")
        public String throwGeneric() {
            throw new RuntimeException("Unexpected failure");
        }
    }

    @Test
    @DisplayName("LlmExceptionHandler đứng trước GlobalExceptionHandler và trả về đúng 502/500 ProblemDetail")
    void shouldHandleLlmExceptionsBeforeGlobalExceptionHandler() throws Exception {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(GlobalExceptionHandler.class, LlmExceptionHandler.class);
            ctx.refresh();

            List<ControllerAdviceBean> adviceBeans = ControllerAdviceBean.findAnnotatedBeans(ctx);
            assertThat(adviceBeans).hasSize(2);
            assertThat(adviceBeans.get(0).getBeanType()).isEqualTo(LlmExceptionHandler.class);
            assertThat(adviceBeans.get(1).getBeanType()).isEqualTo(GlobalExceptionHandler.class);

            Object[] sortedAdvices = adviceBeans.stream()
                    .map(ControllerAdviceBean::resolveBean)
                    .toArray();

            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new DummyController())
                    .setControllerAdvice(sortedAdvices)
                    .build();

            mockMvc.perform(get("/test/llm-call-error"))
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.title").value("LLM Gateway Error"))
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("Dịch vụ AI tạm thời không phản hồi")));

            mockMvc.perform(get("/test/llm-parse-error"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.title").value("LLM Parse Error"));

            mockMvc.perform(get("/test/generic-error"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.error").value("Internal Server Error"));
        }
    }
}
