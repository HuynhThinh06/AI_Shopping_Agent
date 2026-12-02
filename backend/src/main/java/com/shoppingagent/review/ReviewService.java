package com.shoppingagent.review;

import com.shoppingagent.admin.UserRepository;
import com.shoppingagent.product.ProductNotFoundException;
import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.review.dto.ReviewCreateRequest;
import com.shoppingagent.review.dto.ReviewResponseDTO;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.Review;
import com.shoppingagent.shared.entity.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Service xử lý nghiệp vụ Review.
 *
 * Hai chức năng chính:
 *  1. listReviews()  — lấy danh sách review có phân trang
 *  2. createReview() — thêm review mới + cập nhật thống kê sản phẩm
 *
 * Tại sao cần cập nhật product.reviewCount sau mỗi review mới?
 *  → SummarizerService so sánh product.reviewCount với review_summaries.review_count_at_generate.
 *  → Nếu reviewCount không tăng, cache không bao giờ hết hạn → LLM không được gọi lại.
 */
@Slf4j
@Service
public class ReviewService {

    private final ReviewRepository reviewRepository;
    private final ProductRepository productRepository;
    private final ReviewFilterService reviewFilterService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private UserRepository userRepository;

    @org.springframework.beans.factory.annotation.Autowired
    public ReviewService(ReviewRepository reviewRepository,
                         ProductRepository productRepository,
                         @org.springframework.beans.factory.annotation.Autowired(required = false) ReviewFilterService reviewFilterService) {
        this.reviewRepository = reviewRepository;
        this.productRepository = productRepository;
        this.reviewFilterService = reviewFilterService;
    }

    // ── Public API ───────────────────────────────────────────────────────────

    /**
     * Lấy danh sách review của sản phẩm, phân trang.
     * Chỉ lấy review active (is_active = TRUE).
     * Thứ tự sắp xếp do Pageable quyết định — Controller mặc định: createdAt DESC.
     */
    @Transactional(readOnly = true)
    public Page<ReviewResponseDTO> listReviews(Long productId, Pageable pageable) {
        return reviewRepository
                .findByProductIdAndIsActiveTrue(productId, pageable)
                .map(this::toDTO);
    }

    @Transactional(readOnly = true)
    public List<ReviewResponseDTO> getMyReviews(Integer userId) {
        if (userId == null) {
            return List.of();
        }
        return reviewRepository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(this::toDTO)
                .toList();
    }

    /**
     * Thêm review mới cho sản phẩm.
     * Sau khi lưu: tự động tính lại avg_rating và review_count cho sản phẩm.
     *
     * @param productId ID sản phẩm cần đánh giá
     * @param req       Nội dung review từ client (đã qua @Valid ở Controller)
     * @return ReviewResponseDTO của review vừa tạo
     * @throws ProductNotFoundException nếu productId không tồn tại trong DB
     */
    @Transactional
    @org.springframework.cache.annotation.CacheEvict(value = {"productDetails", "featuredProducts"}, allEntries = true)
    public ReviewResponseDTO createReview(Long productId, ReviewCreateRequest req) {
        return createReview(productId, req, null);
    }

    @Transactional
    @org.springframework.cache.annotation.CacheEvict(value = {"productDetails", "featuredProducts"}, allEntries = true)
    public ReviewResponseDTO createReview(Long productId, ReviewCreateRequest req, Integer userId) {
        // Kiểm tra sản phẩm tồn tại
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ProductNotFoundException(productId));

        User author = null;
        if (userId != null && userRepository != null) {
            author = userRepository.findById(userId).orElse(null);
        }

        // Tự động kiểm tra Spam ngay tại thời điểm đăng
        boolean isSpamDetected = reviewFilterService != null && !reviewFilterService.isValid(req.getContent());

        String resolvedReviewerName;
        if (req.getReviewerName() != null && !req.getReviewerName().isBlank()) {
            resolvedReviewerName = req.getReviewerName().trim();
        } else if (author != null && author.getDisplayName() != null && !author.getDisplayName().isBlank()) {
            resolvedReviewerName = author.getDisplayName().trim();
        } else if (author != null && author.getUsername() != null) {
            resolvedReviewerName = author.getUsername();
        } else {
            resolvedReviewerName = "Khách hàng ẩn danh";
        }

        // Xây dựng entity Review
        Review review = Review.builder()
                .product(product)
                .user(author)
                .reviewerName(resolvedReviewerName)
                .content(req.getContent().trim())
                .rating(req.getRating())
                .isSpam(isSpamDetected)
                .isActive(!isSpamDetected) // Nếu là spam, cách ly ngay lập tức (không hiển thị ra catalog)
                .build();

        reviewRepository.save(review);

        if (isSpamDetected) {
            log.warn("[ReviewService] Detected and quarantined spam review for product #{}: '{}'",
                    productId, req.getContent());
        } else {
            log.info("[ReviewService] Review mới hợp lệ: productId={}, rating={}", productId, req.getRating());
            // Chỉ cập nhật thống kê sản phẩm khi review là hợp lệ
            refreshProductStats(product);
        }

        return toDTO(review);
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    /**
     * Tính lại avg_rating và review_count từ DB, lưu vào bảng products.
     * Gọi sau mỗi thao tác thay đổi tập review (thêm mới, soft-delete, mark spam...).
     */
    private void refreshProductStats(Product product) {
        long count  = reviewRepository.countByProductIdAndIsActiveTrue(product.getId());
        Double avg  = reviewRepository.calculateAvgRating(product.getId());

        product.setReviewCount((int) count);

        if (avg != null) {
            // Làm tròn 2 chữ số thập phân theo quy tắc HALF_UP
            // VD: 4.333... → 4.33 | 4.666... → 4.67
            product.setAvgRating(BigDecimal.valueOf(avg)
                    .setScale(2, RoundingMode.HALF_UP));
        } else {
            // Chưa có review active nào → reset về null
            product.setAvgRating(null);
        }

        productRepository.save(product);
        log.debug("[ReviewService] Product {} stats refreshed → count={}, avgRating={}",
                product.getId(), count, product.getAvgRating());
    }

    /** Chuyển entity Review → ReviewResponseDTO trả về client */
    private ReviewResponseDTO toDTO(Review r) {
        return ReviewResponseDTO.builder()
                .id(r.getId())
                .productId(r.getProduct() != null ? r.getProduct().getId() : null)
                .productName(r.getProduct() != null ? r.getProduct().getName() : null)
                .reviewerName(r.getReviewerName())
                .content(r.getContent())
                .rating(r.getRating())
                .isSpam(r.getIsSpam())
                .isActive(r.getIsActive())
                .createdAt(r.getCreatedAt())
                .build();
    }
}
