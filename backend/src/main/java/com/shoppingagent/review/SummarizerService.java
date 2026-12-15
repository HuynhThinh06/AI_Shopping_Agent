package com.shoppingagent.review;

import com.shoppingagent.product.ProductNotFoundException;
import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.review.dto.SummaryDTO;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.Review;
import com.shoppingagent.shared.entity.ReviewSummary;
import com.shoppingagent.shared.llm.LlmClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Tóm tắt review sản phẩm bằng LLM với cơ chế cache.
 * Sử dụng reviewHash để kiểm tra xem danh sách review có thay đổi không.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SummarizerService {

    private final LlmClient llmClient;
    private final ProductRepository productRepository;
    private final ReviewRepository reviewRepository;
    private final ReviewSummaryRepository reviewSummaryRepository;
    private final ReviewFilterService reviewFilterService;

    @Value("${llm.gemini.model:gemini-3.5-flash-lite}")
    private String llmModel;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public SummaryDTO getSummary(Long productId) {
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ProductNotFoundException(productId));

        // 1. Lấy danh sách review hợp lệ
        List<Review> validReviews = reviewRepository.findValidReviews(productId);
        if (validReviews.isEmpty()) {
            log.warn("[Summarizer] No valid reviews for product {}", productId);
            return emptyDTO();
        }

        // 2. Tính toán hash hiện tại của tập review
        String currentHash = generateHash(validReviews);

        // 3. Kiểm tra cache
        ReviewSummary cached = reviewSummaryRepository.findById(productId).orElse(null);
        if (isCacheValid(cached, currentHash)) {
            log.info("[Summarizer] Cache hit for product {}", productId);
            return toDTO(cached, true);
        }

        // 4. Lọc rác
        List<String> filteredContents = reviewFilterService.filter(validReviews);
        if (filteredContents.isEmpty()) {
            log.warn("[Summarizer] All reviews filtered out for product {}", productId);
            return emptyDTO();
        }

        // 5. Gọi LLM tóm tắt BÊN NGOÀI DB transaction (tránh giữ HikariCP connection và rollback mất log failed)
        log.info("[Summarizer] Calling LLM for product {} ({} reviews)", productId, filteredContents.size());
        SummaryDTO result = llmClient.summarizeReviews(product.getName(), filteredContents);

        // 6. Lưu kết quả vào DB trong transaction ngắn (an toàn trước race condition chèn trùng PK)
        ReviewSummary savedSummary = persistSummarySafe(productId, product, result, currentHash);

        result.setLlmModelUsed(savedSummary.getLlmModelUsed());
        result.setGeneratedAt(savedSummary.getGeneratedAt());
        result.setCached(false);
        return result;
    }

    private ReviewSummary persistSummarySafe(Long productId, Product fallbackProduct, SummaryDTO result, String currentHash) {
        try {
            if (transactionManager != null) {
                TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
                return txTemplate.execute(status -> saveOrUpdateSummary(productId, fallbackProduct, result, currentHash));
            }
            return saveOrUpdateSummary(productId, fallbackProduct, result, currentHash);
        } catch (DataIntegrityViolationException ex) {
            log.warn("[Summarizer] Concurrent insert detected for product {}, returning existing summary", productId);
            return reviewSummaryRepository.findById(productId)
                    .orElseGet(() -> ReviewSummary.builder()
                            .productId(productId)
                            .summaryText(result.getSummaryText())
                            .pros(result.getPros())
                            .cons(result.getCons())
                            .llmModelUsed(llmModel)
                            .reviewHash(currentHash)
                            .generatedAt(LocalDateTime.now())
                            .build());
        }
    }

    private ReviewSummary saveOrUpdateSummary(Long productId, Product fallbackProduct, SummaryDTO result, String currentHash) {
        ReviewSummary existing = reviewSummaryRepository.findById(productId).orElse(null);
        ReviewSummary summary = (existing != null) ? existing : new ReviewSummary();
        if (existing == null || summary.getProduct() == null) {
            Product managedProduct = productRepository.findById(productId).orElse(fallbackProduct);
            summary.setProduct(managedProduct);
        }
        summary.setSummaryText(result.getSummaryText());
        summary.setPros(result.getPros());
        summary.setCons(result.getCons());
        summary.setLlmModelUsed(llmModel);
        summary.setReviewHash(currentHash);
        summary.setGeneratedAt(LocalDateTime.now());
        ReviewSummary saved = reviewSummaryRepository.save(summary);
        return saved != null ? saved : summary;
    }

    /**
     * Sinh mã băm mật mã học SHA-256 (64 ký tự Hex) đại diện cho dấu vân tay dữ liệu nguồn (Review Fingerprint).
     * Sắp xếp danh sách theo ID tăng dần để đảm bảo tính tất định (deterministic).
     * Bóc tách và kết hợp: ID, Rating, Trạng thái (isActive, isSpam), Nội dung (Content), Thời điểm cập nhật (updatedAt).
     */
    String generateHash(List<Review> reviews) {
        if (reviews == null || reviews.isEmpty()) {
            return "";
        }
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            List<Review> sortedReviews = reviews.stream()
                    .sorted(java.util.Comparator.comparing(Review::getId, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                    .toList();

            StringBuilder sb = new StringBuilder();
            for (Review r : sortedReviews) {
                sb.append(r.getId()).append(":")
                  .append(r.getRating()).append(":")
                  .append(r.getIsActive()).append(":")
                  .append(r.getIsSpam()).append(":")
                  .append(r.getContent() != null ? r.getContent().trim() : "").append(":")
                  .append(r.getUpdatedAt() != null ? r.getUpdatedAt().toString() : "").append(";");
            }
            byte[] hashBytes = digest.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hashBytes) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            log.error("[Summarizer] SHA-256 algorithm not available, falling back to basic hash", e);
            long count = reviews.size();
            long sumIds = reviews.stream().filter(r -> r.getId() != null).mapToLong(Review::getId).sum();
            return count + "-" + sumIds;
        }
    }

    private boolean isCacheValid(ReviewSummary cached, String currentHash) {
        if (cached == null || cached.getSummaryText() == null) return false;
        return currentHash.equals(cached.getReviewHash());
    }

    private SummaryDTO toDTO(ReviewSummary summary, boolean isCached) {
        SummaryDTO dto = new SummaryDTO();
        dto.setSummaryText(summary.getSummaryText());
        dto.setPros(summary.getPros());
        dto.setCons(summary.getCons());
        dto.setLlmModelUsed(summary.getLlmModelUsed());
        dto.setGeneratedAt(summary.getGeneratedAt());
        dto.setCached(isCached);
        return dto;
    }

    private SummaryDTO emptyDTO() {
        SummaryDTO dto = new SummaryDTO();
        dto.setSummaryText("Chưa có đủ đánh giá để tóm tắt.");
        dto.setPros("");
        dto.setCons("");
        dto.setCached(false);
        return dto;
    }
}
