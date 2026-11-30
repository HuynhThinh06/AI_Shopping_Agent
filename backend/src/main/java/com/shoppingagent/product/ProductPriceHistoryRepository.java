package com.shoppingagent.product;

import com.shoppingagent.shared.entity.ProductPriceHistory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProductPriceHistoryRepository extends JpaRepository<ProductPriceHistory, Long> {

    Optional<ProductPriceHistory> findByProductIdAndRecordedDate(Long productId, LocalDate recordedDate);

    List<ProductPriceHistory> findByProductIdAndRecordedDateGreaterThanEqualOrderByRecordedDateAsc(
            Long productId,
            LocalDate fromDate
    );

    List<ProductPriceHistory> findTop90ByProductIdOrderByRecordedDateDesc(Long productId);

    @Query("SELECT MAX(h.recordedDate) FROM ProductPriceHistory h WHERE h.source = :source")
    Optional<LocalDate> findLatestRecordedDateBySource(@Param("source") String source);

    @Query("SELECT COUNT(DISTINCT h.product.id), MAX(h.recordedAt) FROM ProductPriceHistory h WHERE h.source = :source AND h.recordedDate = :recordedDate")
    List<Object[]> summarizeBySourceAndDate(@Param("source") String source, @Param("recordedDate") LocalDate recordedDate);
}
