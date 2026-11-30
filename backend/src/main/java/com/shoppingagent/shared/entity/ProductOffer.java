package com.shoppingagent.shared.entity;

import com.shoppingagent.product.PriceHistoryService;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(
        name = "product_offers",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_product_offers_url", columnNames = {"product_url"})
        },
        indexes = {
                @Index(name = "idx_product_offers_product", columnList = "product_id"),
                @Index(name = "idx_product_offers_retailer", columnList = "retailer_code")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProductOffer {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", nullable = false)
    private Product product;

    @Column(name = "retailer_code", nullable = false, length = 30)
    private String retailerCode;

    @Column(name = "retailer_name", nullable = false, length = 100)
    private String retailerName;

    @Column(name = "product_url", nullable = false, length = 1000)
    private String productUrl;

    @Column(name = "retailer_sku", length = 120)
    private String retailerSku;

    @Column(nullable = false)
    private Long price;

    @Column(name = "original_price")
    private Long originalPrice;

    @Builder.Default
    @Column(name = "in_stock", nullable = false)
    private Boolean inStock = true;

    @Builder.Default
    @Column(name = "is_active", nullable = false)
    private Boolean isActive = true;

    @Column(name = "last_synced_at")
    private LocalDateTime lastSyncedAt;

    @Column(name = "last_sync_note", length = 255)
    private String lastSyncNote;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Transient
    public Integer getDiscountPercent() {
        return PriceHistoryService.computeDiscountPercent(price, originalPrice);
    }
}
