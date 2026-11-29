package com.shoppingagent.product;

import com.shoppingagent.product.dto.ProductCreateRequest;
import com.shoppingagent.product.dto.ProductDetailDTO;
import com.shoppingagent.product.dto.ProductPriceHistoryDTO;
import com.shoppingagent.product.dto.ProductUpdateRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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

@RestController
@RequestMapping("/products")
@Tag(name = "Products", description = "Quản lý thông tin sản phẩm")
public class ProductController {

    private static final int MAX_BATCH_IDS = 20;

    private final ProductService productService;
    private final PriceHistoryService priceHistoryService;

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
