package com.shoppingagent.product;

import com.shoppingagent.shared.entity.Product;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ProductRepository extends JpaRepository<Product, Long> {

    /**
     * Lấy sản phẩm ứng viên theo ngành hàng, thương hiệu và lọc sơ bộ theo giá.
     * Lọc chi tiết hơn (spec) sẽ thực hiện trong RankingService.
     */
    @Query("""
            SELECT p FROM Product p
            JOIN p.category c
            WHERE LOWER(c.code) = LOWER(:categoryCode)
              AND c.isActive = TRUE
              AND p.isActive = TRUE
              AND (:brand IS NULL OR :brand = '' 
                   OR LOWER(p.brand) = LOWER(:brand) 
                   OR LOWER(p.name) LIKE LOWER(CONCAT('%', :brand, '%'))
                   OR (:brand = 'MacBook' AND (LOWER(p.brand) = 'apple' OR LOWER(p.name) LIKE '%macbook%'))
                   OR (:brand = 'iPhone' AND (LOWER(p.brand) = 'apple' OR LOWER(p.name) LIKE '%iphone%')))
              AND (:budgetMin IS NULL OR p.price >= :budgetMin)
              AND (:budgetMax IS NULL OR p.price <= :budgetMax)
            ORDER BY p.avgRating DESC NULLS LAST, p.id ASC
            """)
    List<Product> findCandidates(@Param("categoryCode") String categoryCode,
                                  @Param("brand") String brand,
                                  @Param("budgetMin") Long budgetMin,
                                  @Param("budgetMax") Long budgetMax);

    default List<Product> findCandidates(String categoryCode, Long budgetMin, Long budgetMax) {
        return findCandidates(categoryCode, null, budgetMin, budgetMax);
    }

    /** Lấy tất cả sản phẩm active của một ngành hàng (dùng cho admin) */
    @Query("SELECT p FROM Product p JOIN p.category c WHERE LOWER(c.code) = LOWER(:code) AND p.isActive = TRUE AND c.isActive = TRUE")
    List<Product> findByCategoryCode(@Param("code") String code);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"category"})
    List<Product> findByIdIn(List<Long> ids);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"category", "images"})
    @Query("SELECT p FROM Product p WHERE p.id = :id")
    java.util.Optional<Product> findDetailById(@Param("id") Long id);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"category", "images"})
    @Query("SELECT p FROM Product p JOIN p.category c WHERE p.id IN :ids AND p.isActive = TRUE AND c.isActive = TRUE")
    List<Product> findDetailByIds(@Param("ids") List<Long> ids);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"category"})
    @Query("SELECT p FROM Product p JOIN p.category c WHERE p.isActive = TRUE AND c.isActive = TRUE")
    Page<Product> findFeaturedProducts(Pageable pageable);

    /**
     * [MỚI - B7] Tìm kiếm sản phẩm với filter tùy chọn + phân trang.
     *
     * Tất cả tham số filter đều nullable:
     *   - categoryCode null → không lọc theo ngành hàng
     *   - minPrice / maxPrice null → không giới hạn giá
     *   - keyword null → không lọc theo tên/hãng
     *
     * keyword khớp cả name lẫn brand (OR), không phân biệt hoa/thường.
     */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"category"})
    @Query(
        value = """
            SELECT p FROM Product p
            JOIN p.category c
            WHERE p.isActive = TRUE
              AND c.isActive = TRUE
              AND (:categoryCode IS NULL OR :categoryCode = '' OR LOWER(c.code) = LOWER(:categoryCode))
              AND (:minPrice     IS NULL OR p.price         >= :minPrice)
              AND (:maxPrice     IS NULL OR p.price         <= :maxPrice)
              AND (:keyword      IS NULL OR :keyword = ''
                   OR LOWER(p.name)  LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(p.brand) LIKE LOWER(CONCAT('%', :keyword, '%')))
            """,
        countQuery = """
            SELECT COUNT(p) FROM Product p
            JOIN p.category c
            WHERE p.isActive = TRUE
              AND c.isActive = TRUE
              AND (:categoryCode IS NULL OR :categoryCode = '' OR LOWER(c.code) = LOWER(:categoryCode))
              AND (:minPrice     IS NULL OR p.price         >= :minPrice)
              AND (:maxPrice     IS NULL OR p.price         <= :maxPrice)
              AND (:keyword      IS NULL OR :keyword = ''
                   OR LOWER(p.name)  LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(p.brand) LIKE LOWER(CONCAT('%', :keyword, '%')))
            """
    )
    Page<Product> searchProducts(
            @Param("categoryCode") String   categoryCode,
            @Param("minPrice")     Long     minPrice,
            @Param("maxPrice")     Long     maxPrice,
            @Param("keyword")      String   keyword,
            Pageable pageable
    );

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"category"})
    @Query(
        value = """
            SELECT p FROM Product p
            JOIN p.category c
            WHERE (:includeInactive = TRUE OR (p.isActive = TRUE AND c.isActive = TRUE))
              AND (:categoryCode IS NULL OR :categoryCode = '' OR LOWER(c.code) = LOWER(:categoryCode))
              AND (:minPrice     IS NULL OR p.price         >= :minPrice)
              AND (:maxPrice     IS NULL OR p.price         <= :maxPrice)
              AND (:keyword      IS NULL OR :keyword = ''
                   OR LOWER(p.name)  LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(p.brand) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(p.sku)   LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR CAST(p.id AS string) = :keyword)
            """,
        countQuery = """
            SELECT COUNT(p) FROM Product p
            JOIN p.category c
            WHERE (:includeInactive = TRUE OR (p.isActive = TRUE AND c.isActive = TRUE))
              AND (:categoryCode IS NULL OR :categoryCode = '' OR LOWER(c.code) = LOWER(:categoryCode))
              AND (:minPrice     IS NULL OR p.price         >= :minPrice)
              AND (:maxPrice     IS NULL OR p.price         <= :maxPrice)
              AND (:keyword      IS NULL OR :keyword = ''
                   OR LOWER(p.name)  LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(p.brand) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(p.sku)   LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR CAST(p.id AS string) = :keyword)
            """
    )
    Page<Product> searchProductsWithInactive(
            @Param("categoryCode")    String   categoryCode,
            @Param("minPrice")        Long     minPrice,
            @Param("maxPrice")        Long     maxPrice,
            @Param("keyword")         String   keyword,
            @Param("includeInactive") boolean  includeInactive,
            Pageable pageable
    );

    long countByIsActiveTrue();

    @Query("SELECT COUNT(p) FROM Product p JOIN p.category c WHERE LOWER(c.code) = LOWER(:code) AND p.isActive = TRUE AND c.isActive = TRUE")
    long countByCategoryCode(@Param("code") String code);

    @Query("""
        SELECT p.brand, COUNT(p.id)
        FROM Product p
        JOIN p.category c
        WHERE LOWER(c.code) = LOWER(:code)
          AND p.isActive = TRUE
          AND c.isActive = TRUE
          AND p.brand IS NOT NULL
        GROUP BY p.brand
        ORDER BY COUNT(p.id) DESC, p.brand ASC
    """)
    List<Object[]> findBrandCountsByCategoryCode(@Param("code") String code);

    java.util.Optional<Product> findBySku(String sku);

    @Query("SELECT p FROM Product p JOIN p.category c WHERE p.isActive = TRUE AND c.isActive = TRUE AND p.productUrl IS NOT NULL AND TRIM(p.productUrl) <> '' ORDER BY p.id ASC")
    List<Product> findActiveWithProductUrl();

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"category", "images"})
    @Query("""
        SELECT p FROM Product p
        JOIN p.category c
        WHERE (:categoryCode IS NULL OR :categoryCode = '' OR LOWER(c.code) = LOWER(:categoryCode))
          AND (:keyword IS NULL OR :keyword = ''
               OR LOWER(p.name) LIKE LOWER(CONCAT('%', :keyword, '%'))
               OR LOWER(p.brand) LIKE LOWER(CONCAT('%', :keyword, '%'))
               OR LOWER(p.sku) LIKE LOWER(CONCAT('%', :keyword, '%')))
        ORDER BY p.id ASC
    """)
    List<Product> findForExport(@Param("categoryCode") String categoryCode, @Param("keyword") String keyword);
}
