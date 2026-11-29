package com.shoppingagent.shared.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Table(
        name = "product_price_history",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_price_history_product_date", columnNames = {"product_id", "recorded_date"})
        },
        indexes = {
                @Index(name = "idx_price_history_product_date", columnList = "product_id, recorded_date")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProductPriceHistory {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", nullable = false)
    private Product product;

    @Column(name = "recorded_date", nullable = false)
    private LocalDate recordedDate;

    @Column(nullable = false)
    private Long price;

    @Column(name = "original_price")
    private Long originalPrice;

    @Column(nullable = false, length = 30)
    private String source;

    @Column(length = 255)
    private String note;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;
}
