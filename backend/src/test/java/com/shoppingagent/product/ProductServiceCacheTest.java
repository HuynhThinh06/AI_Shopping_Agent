package com.shoppingagent.product;

import com.shoppingagent.audit.AuditLogService;
import com.shoppingagent.product.dto.ProductDetailDTO;
import com.shoppingagent.shared.entity.Category;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.service.CloudinaryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.annotation.Cacheable;

import java.lang.reflect.Method;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProductService — Kiểm thử @Cacheable productDetails trên cả 2 overload getById và lọc sản phẩm ẩn")
class ProductServiceCacheTest {

    @Mock
    private ProductRepository productRepository;

    @Mock
    private CategoryRepository categoryRepository;

    @Mock
    private ProductImageRepository productImageRepository;

    @Mock
    private CloudinaryService cloudinaryService;

    @Mock
    private AuditLogService auditLogService;

    @Test
    @DisplayName("CRITICAL #6: Cả 2 overload getById(Long) và getById(Long, boolean) đều khai báo @Cacheable('productDetails')")
    void shouldDeclareCacheableProductDetailsDirectlyOnBothGetByIdOverloads() throws NoSuchMethodException {
        Method singleArg = ProductService.class.getMethod("getById", Long.class);
        Method twoArg = ProductService.class.getMethod("getById", Long.class, boolean.class);

        Cacheable singleCache = singleArg.getAnnotation(Cacheable.class);
        Cacheable twoArgCache = twoArg.getAnnotation(Cacheable.class);

        assertThat(singleCache).isNotNull();
        assertThat(singleCache.value()).containsExactly("productDetails");
        assertThat(singleCache.key()).isEqualTo("#id");

        assertThat(twoArgCache).isNotNull();
        assertThat(twoArgCache.value()).containsExactly("productDetails");
        assertThat(twoArgCache.key()).isEqualTo("#id + ':' + #includeInactive");
    }

    @Test
    @DisplayName("getById(id, false) ẩn sản phẩm isActive=false còn getById(id, true) và getById(id) hoạt động đúng")
    void shouldRespectActiveAndIncludeInactiveBehaviorAcrossOverloads() {
        ProductService service = new ProductService(
                productRepository,
                categoryRepository,
                productImageRepository,
                cloudinaryService,
                auditLogService
        );

        Category activeCat = Category.builder().code("laptop").name("Laptop").isActive(true).build();
        Product activeProduct = Product.builder()
                .id(1L).sku("LAP-1").name("MacBook Air M3").brand("Apple").price(25_000_000L)
                .category(activeCat).isActive(true).build();
        Product inactiveProduct = Product.builder()
                .id(2L).sku("LAP-2").name("Old Laptop").brand("Dell").price(10_000_000L)
                .category(activeCat).isActive(false).build();

        when(productRepository.findDetailById(1L)).thenReturn(Optional.of(activeProduct));
        when(productRepository.findDetailById(2L)).thenReturn(Optional.of(inactiveProduct));

        ProductDetailDTO activeDto = service.getById(1L);
        assertThat(activeDto.getId()).isEqualTo(1L);
        assertThat(activeDto.getName()).isEqualTo("MacBook Air M3");

        assertThatThrownBy(() -> service.getById(2L, false))
                .isInstanceOf(ProductNotFoundException.class);

        ProductDetailDTO inactiveIncluded = service.getById(2L, true);
        assertThat(inactiveIncluded.getId()).isEqualTo(2L);
        assertThat(inactiveIncluded.getIsActive()).isFalse();
    }
}
