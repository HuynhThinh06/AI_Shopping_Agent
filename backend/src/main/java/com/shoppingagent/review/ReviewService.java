package com.shoppingagent.review;

import com.shoppingagent.admin.UserRepository;
import com.shoppingagent.product.ProductNotFoundException;
import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.review.dto.ReviewCreateRequest;
import com.shoppingagent.review.dto.ReviewResponseDTO;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.Review;
import com.shoppingagent.shared.entity.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Slf4j
@Service
public class ReviewService {

    private final ReviewRepository reviewRepository;
    private final ProductRepository productRepository;
    private final ReviewFilterService reviewFilterService;

    @Autowired(required = false)
    private UserRepository userRepository;

    @Autowired
    public ReviewService(ReviewRepository reviewRepository,
                         ProductRepository productRepository,
                         @Autowired(required = false) ReviewFilterService reviewFilterService) {
        this.reviewRepository = reviewRepository;
        this.productRepository = productRepository;
        this.reviewFilterService = reviewFilterService;
    }

    @Transactional(readOnly = true)
    public Page<ReviewResponseDTO> listReviews(Long productId, Pageable pageable) {
        return reviewRepository
                .findByProductIdAndIsActiveTrue(productId, pageable)
                .map(this::toDTO);
    }

    @Transactional(readOnly = true)
    public Page<ReviewResponseDTO> listMyReviews(Integer userId, Pageable pageable) {
        if (userId == null) {
            return Page.empty(pageable);
        }
        return reviewRepository
                .findByUserIdOrderByCreatedAtDesc(userId, pageable)
                .map(this::toDTO);
    }

    @Transactional
    @org.springframework.cache.annotation.CacheEvict(value = {"productDetails", "featuredProducts", "productCatalog", "adminSystemStats", "adminDashboardStats"}, allEntries = true)
    public ReviewResponseDTO createReview(Long productId, ReviewCreateRequest req) {
        return createReview(productId, req, null);
    }

    @Transactional
    @org.springframework.cache.annotation.CacheEvict(value = {"productDetails", "featuredProducts", "productCatalog", "adminSystemStats", "adminDashboardStats"}, allEntries = true)
    public ReviewResponseDTO createReview(Long productId, ReviewCreateRequest req, Integer userId) {
        Product product = productRepository.findById(productId)
                .filter(p -> !Boolean.FALSE.equals(p.getIsActive()))
                .orElseThrow(() -> new ProductNotFoundException(productId));

        User author = null;
        String resolvedReviewerName = (req.getReviewerName() != null && !req.getReviewerName().isBlank())
                ? req.getReviewerName().trim()
                : "Khách hàng ẩn danh";

        if (userId != null && userRepository != null) {
            author = userRepository.findById(userId)
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài khoản người dùng"));
            if (author.getDisplayName() != null && !author.getDisplayName().isBlank()) {
                resolvedReviewerName = author.getDisplayName().trim();
            } else if (author.getUsername() != null && !author.getUsername().isBlank()) {
                resolvedReviewerName = author.getUsername().trim();
            }
        }

        boolean isSpamDetected = reviewFilterService != null && !reviewFilterService.isValid(req.getContent());

        Review review = Review.builder()
                .product(product)
                .user(author)
                .reviewerName(resolvedReviewerName)
                .content(req.getContent().trim())
                .rating(req.getRating())
                .isSpam(isSpamDetected)
                .isActive(!isSpamDetected)
                .build();

        reviewRepository.save(review);

        if (isSpamDetected) {
            log.warn("[ReviewService] Detected and quarantined spam review for product #{} by userId={}",
                    productId, userId);
        } else {
            log.info("[ReviewService] Review mới hợp lệ: productId={}, userId={}, rating={}",
                    productId, userId, req.getRating());
            refreshProductStats(product);
        }

        return toDTO(review);
    }

    private void refreshProductStats(Product product) {
        long count  = reviewRepository.countByProductIdAndIsActiveTrue(product.getId());
        Double avg  = reviewRepository.calculateAvgRating(product.getId());

        product.setReviewCount((int) count);

        if (avg != null) {
            product.setAvgRating(BigDecimal.valueOf(avg)
                    .setScale(2, RoundingMode.HALF_UP));
        } else {
            product.setAvgRating(null);
        }

        productRepository.save(product);
        log.debug("[ReviewService] Product {} stats refreshed → count={}, avgRating={}",
                product.getId(), count, product.getAvgRating());
    }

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
