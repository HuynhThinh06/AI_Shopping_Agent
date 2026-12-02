package com.shoppingagent.product.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AskAiRequest {

    @NotBlank(message = "Câu hỏi không được để trống")
    @Size(max = 300, message = "Câu hỏi tối đa 300 ký tự")
    private String question;
}
