package com.shoppingagent.product;

import com.shoppingagent.product.dto.CategoryFacetDTO;
import com.shoppingagent.product.dto.FacetOptionDTO;
import com.shoppingagent.shared.entity.CategoryAttribute;
import com.shoppingagent.shared.entity.Product;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("CategoryFacetService — Kiểm thử sinh bộ lọc động từ category_attributes cho ngành hàng mới")
class CategoryFacetServiceTest {

    @Mock
    private CategoryRepository categoryRepository;

    @Mock
    private ProductRepository productRepository;

    @InjectMocks
    private CategoryFacetService categoryFacetService;

    @Test
    @DisplayName("MEDIUM #16: Ngành hàng mới ('tablet') sinh facet động từ category_attributes & sản phẩm DB, không fallback hardcoded laptop")
    void shouldBuildDynamicFacetsForTabletInsteadOfHardcodedLaptopFacets() {
        List<CategoryAttribute> tabletAttrs = List.of(
                CategoryAttribute.builder().attributeKey("ram").attributeLabel("RAM").unit("GB").dataType("number").isFilterable(true).build(),
                CategoryAttribute.builder().attributeKey("chipset").attributeLabel("Vi xử lý").dataType("text").isFilterable(true).build(),
                CategoryAttribute.builder().attributeKey("stylus_support").attributeLabel("Bút cảm ứng").dataType("boolean").isFilterable(true).build(),
                CategoryAttribute.builder().attributeKey("battery").attributeLabel("Pin").unit("mAh").dataType("number").isFilterable(true).build()
        );

        Product ipad = Product.builder()
                .id(1L).name("iPad Air M2").brand("Apple").price(16_990_000L)
                .specs(Map.of("ram", 8, "chipset", "Apple M2", "stylus_support", true, "battery", 7600))
                .build();
        Product tabS9 = Product.builder()
                .id(2L).name("Galaxy Tab S9").brand("Samsung").price(18_990_000L)
                .specs(Map.of("ram", 12, "chipset", "Snapdragon 8 Gen 2", "stylus_support", true, "battery", 8400))
                .build();

        when(categoryRepository.findByCategoryCodeAndFilterable("tablet")).thenReturn(tabletAttrs);
        when(productRepository.findBrandCountsByCategoryCode("tablet"))
                .thenReturn(List.of(new Object[]{"Apple", 3L}, new Object[]{"Samsung", 2L}));
        when(productRepository.findByCategoryCode("tablet")).thenReturn(List.of(ipad, tabS9));

        List<CategoryFacetDTO> groups = categoryFacetService.getFacetsForCategory("tablet");

        assertThat(groups)
                .extracting(CategoryFacetDTO::getGroupKey)
                .containsExactly("brand", "price", "ram", "chipset", "feature");

        CategoryFacetDTO brandGroup = groups.get(0);
        assertThat(brandGroup.getOptions())
                .extracting(FacetOptionDTO::getId)
                .containsExactly("apple", "samsung");

        CategoryFacetDTO priceGroup = groups.get(1);
        assertThat(priceGroup.getOptions().get(0).getLabel()).isEqualTo("< 2 triệu");

        CategoryFacetDTO ramGroup = groups.get(2);
        assertThat(ramGroup.getOptions())
                .extracting(FacetOptionDTO::getLabel)
                .containsExactly("8GB", "12GB");

        CategoryFacetDTO chipsetGroup = groups.get(3);
        assertThat(chipsetGroup.getOptions())
                .extracting(FacetOptionDTO::getLabel)
                .containsExactly("Apple M2", "Snapdragon 8 Gen 2")
                .doesNotContain("Intel Core Ultra (AI Boost)", "AMD Ryzen (5 / 7 / 8000 Series)");

        CategoryFacetDTO featureGroup = groups.get(4);
        assertThat(featureGroup.getOptions())
                .extracting(FacetOptionDTO::getLabel)
                .contains("Có Bút cảm ứng", "Pin ≥ 8400 mAh");
    }
}
