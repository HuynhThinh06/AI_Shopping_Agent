package com.shoppingagent.shared.entity;

import com.shoppingagent.shared.config.JsonbConverter;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Entity
@Table(name = "products")
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
public class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "category_id", nullable = false)
    private Category category;

    @Column(unique = true, length = 100)
    private String sku;

    @Column(nullable = false, length = 500)
    private String name;

    @Column(length = 100)
    private String brand;

    @Builder.Default
    @Column(name = "stock_quantity", nullable = false)
    private Integer stockQuantity = 0;

    /** Giá sản phẩm hiện tại / khuyến mãi tính bằng VNĐ */
    @Column(nullable = false)
    private Long price;

    /** Giá niêm yết gốc trước khuyến mãi (nullable để tương thích dữ liệu cũ) */
    @Column(name = "original_price")
    private Long originalPrice;

    /** Thời điểm cập nhật giá gần nhất */
    @Column(name = "price_updated_at")
    private LocalDateTime priceUpdatedAt;

    @Transient
    public Integer getDiscountPercent() {
        if (originalPrice == null || price == null || originalPrice <= price || originalPrice <= 0) {
            return null;
        }
        int pct = (int) Math.round(((double) (originalPrice - price) / originalPrice) * 100.0);
        return Math.max(1, Math.min(99, pct));
    }

    @Column(name = "product_url", columnDefinition = "TEXT")
    private String productUrl;

    @Column(name = "avg_rating", columnDefinition = "numeric(3,2)")
    private BigDecimal avgRating;

    @Builder.Default
    @Column(name = "review_count")
    private Integer reviewCount = 0;

    /**
     * Thông số kỹ thuật dạng JSONB, vd: {"ram": 16, "cpu": "i5-1235U"}
     * Khóa phải khớp với category_attributes.attribute_key
     */
    @JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    private Map<String, Object> specs;

    @Builder.Default
    @Column(name = "is_active")
    private Boolean isActive = true;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @OneToMany(mappedBy = "product", fetch = FetchType.LAZY)
    private List<Review> reviews;

    @org.hibernate.annotations.BatchSize(size = 50)
    @OneToMany(mappedBy = "product", fetch = FetchType.LAZY, cascade = CascadeType.ALL, orphanRemoval = true)
    private List<ProductImage> images;
}
