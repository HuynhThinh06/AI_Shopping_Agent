package com.shoppingagent.product;

import com.shoppingagent.product.dto.AskAiRequest;
import com.shoppingagent.product.dto.AskAiResponse;
import com.shoppingagent.product.dto.ProductCreateRequest;
import com.shoppingagent.product.dto.ProductDetailDTO;
import com.shoppingagent.product.dto.ProductPriceHistoryDTO;
import com.shoppingagent.product.dto.ProductUpdateRequest;
import com.shoppingagent.shared.exception.TooManyRequestsException;
import com.shoppingagent.shared.llm.LlmClient;
import com.shoppingagent.shared.security.ClientIpResolver;
import com.shoppingagent.shared.security.RateLimiterService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/products")
@Tag(name = "Products", description = "Quản lý thông tin sản phẩm")
public class ProductController {

    private static final int MAX_BATCH_IDS = 20;
    private static final int ASK_AI_MAX_PER_MIN = 15;
    private static final long ASK_AI_WINDOW_MS = 60_000L;

    private final ProductService productService;
    private final PriceHistoryService priceHistoryService;

    @Autowired(required = false)
    private LlmClient llmClient;

    @Autowired(required = false)
    private RateLimiterService rateLimiterService;

    @Autowired(required = false)
    private ClientIpResolver clientIpResolver;

    @Autowired
    public ProductController(ProductService productService, PriceHistoryService priceHistoryService) {
        this.productService = productService;
        this.priceHistoryService = priceHistoryService;
    }

    public ProductController(ProductService productService) {
        this(productService, null);
    }

    @GetMapping
    @Operation(
        summary     = "Danh sách sản phẩm (filter + phân trang)",
        description = "Tất cả tham số đều tùy chọn. Chỉ Admin mới được phép xem sản phẩm đã ẩn (includeInactive=true)."
    )
    public ResponseEntity<Page<ProductDetailDTO>> searchProducts(
            @Parameter(description = "Mã ngành hàng: `laptop` hoặc `phone`")
            @RequestParam(required = false) String categoryCode,
            @Parameter(description = "Giá tối thiểu (VNĐ), ví dụ: 10000000")
            @RequestParam(required = false) Long   minPrice,
            @Parameter(description = "Giá tối đa (VNĐ), ví dụ: 25000000")
            @RequestParam(required = false) Long   maxPrice,
            @Parameter(description = "Từ khoá tìm trong tên sản phẩm hoặc thương hiệu")
            @RequestParam(required = false) String keyword,
            @Parameter(description = "Số trang, bắt đầu từ 0")
            @RequestParam(defaultValue = "0")  int page,
            @Parameter(description = "Số sản phẩm mỗi trang, tối đa 100")
            @RequestParam(defaultValue = "20") int size,
            @Parameter(description = "Bao gồm cả sản phẩm đã ẩn/ngừng bán (chỉ dành cho Admin)")
            @RequestParam(defaultValue = "false") boolean includeInactive) {

        if (includeInactive && !isAdmin()) {
            throw new AccessDeniedException("Chỉ Quản trị viên mới được phép truy xuất sản phẩm đã ẩn");
        }

        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        return ResponseEntity.ok(
                productService.searchProducts(categoryCode, minPrice, maxPrice, keyword, safePage, safeSize, includeInactive));
    }

    @GetMapping("/featured")
    @Operation(summary = "Lấy danh sách sản phẩm nổi bật (sắp xếp theo avg_rating giảm dần)")
    public ResponseEntity<List<ProductDetailDTO>> getFeaturedProducts(
            @RequestParam(defaultValue = "8") int limit) {
        return ResponseEntity.ok(productService.getFeaturedProducts(limit));
    }

    @GetMapping("/compare")
    @Operation(summary = "Lấy danh sách sản phẩm để so sánh đa chiều (tối đa 20 sản phẩm)")
    public ResponseEntity<List<ProductDetailDTO>> compareProducts(
            @RequestParam List<Long> ids) {
        validateBatchIds(ids);
        return ResponseEntity.ok(productService.getProductsForComparison(ids, isAdmin()));
    }

    @GetMapping("/by-ids")
    @Operation(summary = "Lấy danh sách chi tiết sản phẩm theo mảng ID (Batch query tối ưu, tối đa 20 ID)")
    public ResponseEntity<List<ProductDetailDTO>> getProductsByIds(
            @RequestParam List<Long> ids) {
        validateBatchIds(ids);
        return ResponseEntity.ok(productService.getProductsForComparison(ids, isAdmin()));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Lấy chi tiết sản phẩm theo ID")
    public ResponseEntity<ProductDetailDTO> getProduct(@PathVariable Long id) {
        return ResponseEntity.ok(productService.getById(id, isAdmin()));
    }

    @GetMapping("/{id}/price-history")
    @Operation(summary = "Lấy lịch sử biến động giá theo ngày của sản phẩm (7-365 ngày)")
    public ResponseEntity<ProductPriceHistoryDTO> getPriceHistory(
            @PathVariable Long id,
            @RequestParam(defaultValue = "30") int days) {
        return ResponseEntity.ok(priceHistoryService.getPriceHistory(id, days, isAdmin()));
    }

    @PostMapping("/{id}/ask-ai")
    @Operation(summary = "Hỏi trợ lý Gemini AI về một sản phẩm cụ thể dựa trên thông số thực tế")
    public ResponseEntity<AskAiResponse> askAiAboutProduct(
            @PathVariable Long id,
            @Valid @RequestBody AskAiRequest request,
            HttpServletRequest httpRequest) {
        if (rateLimiterService != null) {
            String clientIp = clientIpResolver != null
                    ? clientIpResolver.resolveClientIp(httpRequest)
                    : (httpRequest != null && httpRequest.getRemoteAddr() != null ? httpRequest.getRemoteAddr() : "127.0.0.1");
            String key = "ask_ai:ip:" + clientIp;
            if (!rateLimiterService.tryConsume(key, ASK_AI_MAX_PER_MIN, ASK_AI_WINDOW_MS)) {
                long wait = rateLimiterService.getRemainingSeconds(key, ASK_AI_WINDOW_MS);
                throw new TooManyRequestsException("Bạn đang hỏi AI quá nhanh. Vui lòng thử lại sau " + wait + " giây.");
            }
        }

        ProductDetailDTO product = productService.getById(id, isAdmin());
        String specsSummary = formatSpecsForPrompt(product.getSpecs());
        Double avgRatingVal = product.getAvgRating() != null ? product.getAvgRating().doubleValue() : null;

        if (llmClient != null) {
            try {
                String answer = llmClient.answerProductQuestion(
                        product.getName(),
                        product.getCategoryCode(),
                        product.getPrice(),
                        specsSummary,
                        avgRatingVal,
                        product.getReviewCount(),
                        request.getQuestion()
                );
                if (answer != null && !answer.isBlank()) {
                    return ResponseEntity.ok(AskAiResponse.builder()
                            .answer(answer)
                            .source("gemini")
                            .model("gemini")
                            .build());
                }
            } catch (Exception ex) {
                log.warn("[Product AskAI] Gemini call failed for product #{}, falling back: {}", id, ex.getMessage());
            }
        }

        return ResponseEntity.ok(AskAiResponse.builder()
                .answer(buildCategoryAwareFallbackAnswer(product, request.getQuestion()))
                .source("fallback")
                .model("spec-analyzer")
                .build());
    }

    private String formatSpecsForPrompt(Map<String, Object> specs) {
        if (specs == null || specs.isEmpty()) {
            return "Chưa có bảng thông số chi tiết";
        }
        return specs.entrySet().stream()
                .filter(e -> e.getValue() != null && !String.valueOf(e.getValue()).isBlank())
                .map(e -> e.getKey() + ": " + e.getValue())
                .collect(Collectors.joining("; "));
    }

    private String buildCategoryAwareFallbackAnswer(ProductDetailDTO product, String question) {
        Map<String, Object> specs = product.getSpecs() != null ? product.getSpecs() : Map.of();
        String catLower = product.getCategoryCode() != null ? product.getCategoryCode().toLowerCase() : "";
        boolean isPhone = catLower.contains("phone");
        boolean isLaptop = catLower.isEmpty() || catLower.contains("laptop") || catLower.contains("macbook");
        String qLower = question != null ? question.toLowerCase() : "";
        String priceStr = product.getPrice() != null ? String.format("%,d đ", product.getPrice()) : "đang cập nhật";

        if (isPhone) {
            Object chipset = specs.getOrDefault("chipset", specs.get("cpu"));
            Object ram = specs.get("ram");
            Object battery = specs.get("battery");
            Object camera = specs.getOrDefault("rear_camera", specs.get("camera"));
            Object refreshRate = specs.get("refresh_rate");

            if (qLower.contains("chụp") || qLower.contains("camera") || qLower.contains("ảnh")) {
                return String.format("%s trang bị cụm camera %s kết hợp vi xử lý %s. Ở phân khúc %s, máy đáp ứng tốt nhu cầu chụp ảnh hàng ngày, chân dung và quay video chia sẻ mạng xã hội.",
                        product.getName(),
                        camera != null ? camera + (String.valueOf(camera).toUpperCase().contains("MP") ? "" : " MP") : "tiêu chuẩn hãng",
                        chipset != null ? chipset : "hiện đại",
                        priceStr);
            }
            if (qLower.contains("pin") || qLower.contains("sạc")) {
                Object charging = specs.get("charging");
                return String.format("%s sở hữu viên pin %s%s. Với dung lượng này, máy đủ đáp ứng trọn vẹn một ngày sử dụng hỗn hợp nghe gọi, lướt web và xem video.",
                        product.getName(),
                        battery != null ? battery + (String.valueOf(battery).toUpperCase().contains("MAH") ? "" : " mAh") : "tiêu chuẩn",
                        charging != null ? " kèm hỗ trợ sạc " + charging + (String.valueOf(charging).toUpperCase().contains("W") ? "" : "W") : "");
            }
            if (qLower.contains("game") || qLower.contains("chơi")) {
                return String.format("Với vi xử lý %s, RAM %s và màn hình %s, %s chiến mượt các tựa game di động phổ biến như Liên Quân Mobile, Tốc Chiến và có thể chơi ổn các game 3D nặng khi thiết lập đồ họa phù hợp.",
                        chipset != null ? chipset : "chính hãng",
                        ram != null ? ram + (String.valueOf(ram).toUpperCase().contains("GB") ? "" : " GB") : "tiêu chuẩn",
                        refreshRate != null ? refreshRate + " Hz" : "sắc nét",
                        product.getName());
            }
            return String.format("Theo thông số của %s (chipset %s, RAM %s, pin %s), sản phẩm phù hợp với nhu cầu sử dụng điện thoại trong tầm giá %s.",
                    product.getName(),
                    chipset != null ? chipset : "tiêu chuẩn",
                    ram != null ? ram + (String.valueOf(ram).toUpperCase().contains("GB") ? "" : " GB") : "đủ dùng",
                    battery != null ? battery + (String.valueOf(battery).toUpperCase().contains("MAH") ? "" : " mAh") : "bền bỉ",
                    priceStr);
        } else if (isLaptop) {
            Object cpu = specs.get("cpu");
            Object vga = specs.getOrDefault("vga", specs.get("gpu"));
            Object ram = specs.get("ram");
            Object battery = specs.get("battery");
            String ramFormatted = ram != null
                    ? ram + (String.valueOf(ram).toUpperCase().contains("GB") ? "" : " GB")
                    : null;

            if (qLower.contains("game") || qLower.contains("đồ họa") || qLower.contains("chơi")) {
                String vgaStr = vga != null ? String.valueOf(vga) : "đồ họa tích hợp";
                boolean hasDedicatedGpu = vgaStr.toLowerCase().contains("rtx") || vgaStr.toLowerCase().contains("gtx");
                return hasDedicatedGpu
                        ? String.format("%s sử dụng card rời %s kết hợp CPU %s và RAM %s, đáp ứng tốt cả game eSports lẫn dựng phim/đồ họa 3D ở phân khúc %s.",
                                product.getName(), vgaStr, cpu != null ? cpu : "mạnh mẽ", ramFormatted != null ? ramFormatted : "dồi dào", priceStr)
                        : String.format("%s dùng %s và CPU %s (RAM %s), tối ưu cho học tập, văn phòng, code web và chơi mượt các game nhẹ như LOL ở mức thiết lập phù hợp.",
                                product.getName(), vgaStr, cpu != null ? cpu : "tiết kiệm điện", ramFormatted != null ? ramFormatted : "tiêu chuẩn");
            }
            if (qLower.contains("pin") || qLower.contains("thời lượng")) {
                return String.format("%s trang bị pin %s cùng bộ xử lý %s, đáp ứng tốt một buổi làm việc văn phòng hoặc học tập di động không cần cắm sạc liên tục.",
                        product.getName(),
                        battery != null ? battery + (String.valueOf(battery).toUpperCase().contains("WH") ? "" : " Wh") : "tiêu chuẩn",
                        cpu != null ? cpu : "hiện đại");
            }
            return String.format("Dựa trên cấu hình thực tế của %s (CPU %s, RAM %s, giá %s), máy đáp ứng ổn định các tác vụ làm việc, học tập và đa nhiệm trong phân khúc.",
                    product.getName(),
                    cpu != null ? cpu : "chính hãng",
                    ramFormatted != null ? ramFormatted : "tiêu chuẩn",
                    priceStr);
        } else {
            String specsSnippet = specs.isEmpty()
                    ? "thông số đang được cập nhật"
                    : specs.entrySet().stream()
                            .filter(e -> e.getValue() != null && !String.valueOf(e.getValue()).isBlank())
                            .limit(4)
                            .map(e -> e.getKey() + ": " + e.getValue())
                            .collect(Collectors.joining(", "));
            return String.format("Dựa trên dữ liệu thực tế của %s (ngành hàng %s, giá %s, thông số: %s), sản phẩm đáp ứng tốt nhu cầu sử dụng tương ứng trong phân khúc.",
                    product.getName(), product.getCategoryCode(), priceStr, specsSnippet);
        }
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Tạo sản phẩm mới (dạng JSON)")
    public ResponseEntity<ProductDetailDTO> createProductJson(
            @Valid @RequestBody ProductCreateRequest request) {
        return ResponseEntity.ok(productService.createProduct(request, null));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Tạo sản phẩm mới (có kèm upload ảnh)")
    public ResponseEntity<ProductDetailDTO> createProduct(
            @Valid @RequestPart("product") ProductCreateRequest request,
            @RequestPart(value = "images", required = false) List<MultipartFile> images) {
        return ResponseEntity.ok(productService.createProduct(request, images));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Cập nhật sản phẩm (dạng JSON)")
    public ResponseEntity<ProductDetailDTO> updateProductJson(
            @PathVariable Long id,
            @Valid @RequestBody ProductUpdateRequest request) {
        return ResponseEntity.ok(productService.updateProduct(id, request, null));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Cập nhật sản phẩm (kèm upload ảnh mới)")
    public ResponseEntity<ProductDetailDTO> updateProductMultipart(
            @PathVariable Long id,
            @Valid @RequestPart("product") ProductUpdateRequest request,
            @RequestPart(value = "images", required = false) List<MultipartFile> images) {
        return ResponseEntity.ok(productService.updateProduct(id, request, images));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Xóa mềm sản phẩm (ẩn khỏi catalog và tìm kiếm)")
    public ResponseEntity<Void> deleteProduct(@PathVariable Long id) {
        productService.deleteProduct(id);
        return ResponseEntity.noContent().build();
    }

    private void validateBatchIds(List<Long> ids) {
        if (ids != null && ids.size() > MAX_BATCH_IDS) {
            throw new IllegalArgumentException("Chỉ hỗ trợ truy vấn tối đa " + MAX_BATCH_IDS + " sản phẩm mỗi lần");
        }
    }

    private boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        return auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equalsIgnoreCase(a.getAuthority()));
    }
}
