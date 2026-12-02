package com.shoppingagent.review;

import com.shoppingagent.review.dto.ReviewResponseDTO;
import com.shoppingagent.shared.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/reviews")
@RequiredArgsConstructor
@Tag(name = "User Reviews", description = "Quản lý danh sách đánh giá cá nhân của người dùng")
public class UserReviewController {

    private final ReviewService reviewService;

    @GetMapping("/my")
    @Operation(summary = "Lấy tất cả đánh giá do tài khoản hiện tại đã gửi (bao gồm trạng thái isSpam)")
    public ResponseEntity<List<ReviewResponseDTO>> getMyReviews(@AuthenticationPrincipal UserPrincipal principal) {
        if (principal == null) {
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.ok(reviewService.getMyReviews(principal.getId()));
    }
}
