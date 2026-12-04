package com.shoppingagent.search.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Kết quả LLM trích xuất từ câu truy vấn ngôn ngữ tự nhiên.
 * Được deserialize trực tiếp từ JSON response của Gemini.
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ExtractedCriteria {

    /** Mã ngành hàng: laptop / phone */
    private String categoryCode;

    /** Ngân sách tối đa (VNĐ), null nếu không đề cập */
    private Long budgetMax;

    /** Ngân sách tối thiểu (VNĐ), null nếu không đề cập */
    private Long budgetMin;

    /** Ngân sách mục tiêu khi khách dùng "tầm X triệu" / "khoảng X triệu" (VNĐ), null nếu là ngưỡng cứng dưới/trên */
    private Long targetBudget;

    /** Đối tượng người dùng: student, gamer, office, designer... null nếu không rõ */
    private String target;

    /** Thương hiệu mong muốn: MacBook, Dell, Asus, HP, Lenovo, iPhone, Samsung... null nếu không chỉ định */
    private String brand;

    /** Danh sách thương hiệu bị khách hàng loại trừ / phủ định (vd: "ngoại trừ Asus" -> ["Asus"]) */
    private List<String> excludedBrands = new ArrayList<>();

    /**
     * Thông số kỹ thuật yêu cầu.
     * Key = attribute_key (vd: "ram"), Value = giá trị yêu cầu (vd: "16" hoặc ">=16")
     */
    private Map<String, String> requiredSpecs = new HashMap<>();

    private Double weightPrice;
    private Double weightRating;
    private Double weightSpec;
}

