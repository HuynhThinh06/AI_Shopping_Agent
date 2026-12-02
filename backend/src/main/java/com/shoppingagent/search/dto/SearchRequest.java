package com.shoppingagent.search.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SearchRequest {

    /** Câu hỏi ngôn ngữ tự nhiên của người dùng */
    @NotBlank(message = "Query text must not be blank")
    @Size(max = 500, message = "Câu truy vấn tối đa 500 ký tự")
    @JsonAlias({"query", "q"})
    private String queryText;

    /** Session ID cho khách vãng lai (tuỳ chọn) */
    @Size(max = 100, message = "Session ID tối đa 100 ký tự")
    private String sessionId;

    /** Số lượng sản phẩm tối đa trả về (mặc định 10, giới hạn 1..30) */
    @Min(value = 1, message = "topK tối thiểu là 1")
    @Max(value = 30, message = "topK tối đa là 30")
    private Integer topK = 10;
}
