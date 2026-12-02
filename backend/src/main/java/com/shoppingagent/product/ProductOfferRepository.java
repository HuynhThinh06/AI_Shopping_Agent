package com.shoppingagent.product;

import com.shoppingagent.shared.entity.ProductOffer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ProductOfferRepository extends JpaRepository<ProductOffer, Long> {

    List<ProductOffer> findByProductIdOrderByIsActiveDescInStockDescPriceAsc(Long productId);

    List<ProductOffer> findByProductIdAndIsActiveTrueOrderByInStockDescPriceAsc(Long productId);

    Optional<ProductOffer> findByProductUrl(String productUrl);

    @Query("SELECT po FROM ProductOffer po JOIN FETCH po.product p " +
           "WHERE po.isActive = true AND po.productUrl IS NOT NULL " +
           "ORDER BY po.lastSyncedAt ASC NULLS FIRST, po.id ASC")
    List<ProductOffer> findAllActiveOffersForSync();

    @Query("SELECT po.product.id, COUNT(po) FROM ProductOffer po " +
           "WHERE po.isActive = true AND po.product.id IN :productIds GROUP BY po.product.id")
    List<Object[]> countActiveOffersByProductIds(@Param("productIds") List<Long> productIds);
}
