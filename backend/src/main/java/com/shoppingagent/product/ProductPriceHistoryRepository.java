package com.shoppingagent.product;

import com.shoppingagent.shared.entity.ProductPriceHistory;
import org.springframework.data.jpa.repository.JpaRepository;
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
}
