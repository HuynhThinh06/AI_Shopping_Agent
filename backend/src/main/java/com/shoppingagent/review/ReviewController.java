package com.shoppingagent.review;

import com.shoppingagent.review.dto.ReviewCreateRequest;
import com.shoppingagent.review.dto.ReviewResponseDTO;
import com.shoppingagent.review.dto.SummaryDTO;
import com.shoppingagent.shared.exception.TooManyRequestsException;
import com.shoppingagent.shared.security.ClientIpResolver;
import com.shoppingagent.shared.security.RateLimiterService;
import com.shoppingagent.shared.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/products/{productId}")
@RequiredArgsConstructor
@Tag(name = "Reviews", description = "Đánh giá sản phẩm và tóm tắt AI")
public class ReviewController {

    private static final int REVIEW_MAX_PER_10_MIN = 5;
    private static final long REVIEW_WINDOW_MS = 600_000L;
    private static final int SUMMARY_MAX_PER_MIN = 30;
    private static final long SUMMARY_WINDOW_MS = 60_000L;

    private final ReviewService     reviewService;
    private final SummarizerService summarizerService;

    @Autowired(required = false)
    private RateLimiterService rateLimiterService;

    @Autowired(required = false)
    private ClientIpResolver clientIpResolver;

    @GetMapping("/reviews")
    @Operation(
        summary     = "Danh sách review của sản phẩm (phân trang)",
        description = "Trả về các review đang active, sắp xếp theo ngày mới nhất."
    )
    public ResponseEntity<Page<ReviewResponseDTO>> listReviews(
            @PathVariable Long productId,
            @Parameter(description = "Số trang, bắt đầu từ 0")
            @RequestParam(defaultValue = "0")  int page,
            @Parameter(description = "Số review mỗi trang, tối đa 50")
            @RequestParam(defaultValue = "10") int size) {

        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 50);
        Pageable pageable = PageRequest.of(
                safePage,
                safeSize,
                Sort.by("createdAt").descending()
        );
        return ResponseEntity.ok(reviewService.listReviews(productId, pageable));
    }

    @PostMapping("/reviews")
    @Operation(
        summary     = "Thêm review mới cho sản phẩm (yêu cầu đăng nhập)",
        description = "Chỉ người dùng đã đăng nhập mới có thể gửi đánh giá sản phẩm."
    )
    public ResponseEntity<ReviewResponseDTO> createReview(
            @PathVariable Long productId,
            @Valid @RequestBody ReviewCreateRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {

        if (principal == null || principal.getId() == null) {
            return ResponseEntity.status(401).build();
        }

        if (rateLimiterService != null) {
            String key = "review:user:" + principal.getId();
            if (!rateLimiterService.tryConsume(key, REVIEW_MAX_PER_10_MIN, REVIEW_WINDOW_MS)) {
                long wait = rateLimiterService.getRemainingSeconds(key, REVIEW_WINDOW_MS);
                throw new TooManyRequestsException("Bạn đang gửi đánh giá quá nhanh. Vui lòng thử lại sau " + wait + " giây.");
            }
        }

        return ResponseEntity.ok(reviewService.createReview(productId, request, principal.getId()));
    }

    @GetMapping("/summary")
    @Operation(
        summary     = "Lấy tóm tắt AI ưu/nhược điểm sản phẩm (có cache)"
    )
    public ResponseEntity<SummaryDTO> getSummary(
            @PathVariable Long productId,
            HttpServletRequest httpRequest) {
        if (rateLimiterService != null) {
            String clientIp = clientIpResolver != null
                    ? clientIpResolver.resolveClientIp(httpRequest)
                    : (httpRequest != null && httpRequest.getRemoteAddr() != null ? httpRequest.getRemoteAddr() : "127.0.0.1");
            String key = "summary:ip:" + clientIp;
            if (!rateLimiterService.tryConsume(key, SUMMARY_MAX_PER_MIN, SUMMARY_WINDOW_MS)) {
                long wait = rateLimiterService.getRemainingSeconds(key, SUMMARY_WINDOW_MS);
                throw new TooManyRequestsException("Bạn đã yêu cầu tóm tắt AI quá nhiều lần. Vui lòng thử lại sau " + wait + " giây.");
            }
        }
        return ResponseEntity.ok(summarizerService.getSummary(productId));
    }
}
