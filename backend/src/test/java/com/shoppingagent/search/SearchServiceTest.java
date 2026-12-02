package com.shoppingagent.search;

import com.shoppingagent.admin.UserRepository;
import com.shoppingagent.product.CategoryRepository;
import com.shoppingagent.product.ProductImageRepository;
import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.product.ProductSpecRepository;
import com.shoppingagent.search.dto.ExtractedCriteria;
import com.shoppingagent.search.dto.RankedProduct;
import com.shoppingagent.search.dto.SearchRequest;
import com.shoppingagent.search.dto.SearchResponse;
import com.shoppingagent.shared.entity.Category;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.SearchQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("SearchService — Kiểm thử loại trừ thương hiệu phủ định & áp dụng trọng số Admin")
class SearchServiceTest {

    @Mock
    private QueryParserService queryParserService;

    @Mock
    private LLMRerankingService llmRerankingService;

    @Mock
    private ProductRepository productRepository;

    @Mock
    private ProductSpecRepository productSpecRepository;

    @Mock
    private CategoryRepository categoryRepository;

    @Mock
    private SearchQueryRepository searchQueryRepository;

    @Mock
    private SearchResultRepository searchResultRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private ProductImageRepository productImageRepository;

    private RankingService rankingService;
    private SearchService searchService;

    @BeforeEach
    void setUp() {
        rankingService = new RankingService(productRepository, productImageRepository);
        searchService = new SearchService(
                queryParserService,
                rankingService,
                llmRerankingService,
                productRepository,
                productSpecRepository,
                categoryRepository,
                searchQueryRepository,
                searchResultRepository,
                userRepository
        );

        lenient().when(productImageRepository.findByProductIds(anyCollection())).thenReturn(List.of());
        lenient().when(categoryRepository.findByCode("laptop"))
                .thenReturn(Optional.of(Category.builder().id(1).code("laptop").name("Laptop").build()));
        lenient().when(categoryRepository.findWeightsByCategoryCode("laptop"))
                .thenReturn(Map.of("price", 0.35, "rating", 0.20, "spec_match", 0.45));
        lenient().when(searchQueryRepository.save(any(SearchQuery.class)))
                .thenAnswer(inv -> {
                    SearchQuery q = inv.getArgument(0);
                    q.setId(100L);
                    return q;
                });
    }

    @Test
    @DisplayName("Loại bỏ 100% sản phẩm thuộc hãng bị phủ định ('ngoại trừ Asus') ngay từ tập ứng viên chính")
    void shouldExcludeNegatedBrandsAcrossPrimaryAndFallbackQueries() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");
        criteria.setBrand(null);
        criteria.setExcludedBrands(List.of("Asus"));
        criteria.setBudgetMax(25_000_000L);

        Product asus = buildProduct(1L, "Asus Zenbook 14 OLED", "Asus", 22_000_000L, "4.9");
        Product dell = buildProduct(2L, "Dell Inspiron 14", "Dell", 21_000_000L, "4.6");
        Product hp = buildProduct(3L, "HP Pavilion 15", "HP", 20_500_000L, "4.5");

        when(queryParserService.parse("Laptop lập trình dưới 25 triệu ngoại trừ Asus", "laptop"))
                .thenReturn(criteria);
        when(productRepository.findCandidates("laptop", null, null, 25_000_000L))
                .thenReturn(List.of(asus, dell, hp));
        when(llmRerankingService.rerank(anyString(), anyList(), anyInt()))
                .thenAnswer(inv -> inv.getArgument(1));

        SearchRequest req = buildRequest("Laptop lập trình dưới 25 triệu ngoại trừ Asus", 5);

        SearchResponse res = searchService.search(req, null);

        assertThat(res.getTotalMatched()).isEqualTo(2);
        assertThat(res.getResults())
                .extracting(RankedProduct::getBrand)
                .containsExactlyInAnyOrder("Dell", "HP")
                .doesNotContain("Asus");
    }

    @Test
    @DisplayName("Kích hoạt fallback nếu lọc strict chỉ toàn hãng bị loại trừ, và vẫn loại trừ hãng đó ở tập fallback")
    void shouldTriggerFallbackWhenStrictPoolOnlyContainedExcludedBrand() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");
        criteria.setBrand(null);
        criteria.setExcludedBrands(List.of("Asus"));
        criteria.setBudgetMax(25_000_000L);
        criteria.setRequiredSpecs(Map.of("ram", ">=16"));

        Product asusStrict = buildProduct(1L, "Asus Vivobook 16", "Asus", 23_000_000L, "4.8");
        Product asusFallback = buildProduct(2L, "Asus TUF Gaming", "Asus", 26_000_000L, "4.7");
        Product lenovoFallback = buildProduct(3L, "Lenovo IdeaPad Slim 5", "Lenovo", 26_500_000L, "4.6");

        when(queryParserService.parse("Laptop RAM 16GB dưới 25 triệu ngoại trừ Asus", "laptop"))
                .thenReturn(criteria);
        when(productSpecRepository.findCandidatesWithSpecs(
                eq("laptop"), isNull(), isNull(), eq(25_000_000L), anyMap()))
                .thenReturn(List.of(asusStrict));
        when(productRepository.findCandidates(eq("laptop"), isNull(), isNull(), eq(35_000_000L)))
                .thenReturn(List.of(asusFallback, lenovoFallback));

        SearchRequest req = buildRequest("Laptop RAM 16GB dưới 25 triệu ngoại trừ Asus", 5);

        SearchResponse res = searchService.search(req, null);

        assertThat(res.getTotalMatched()).isEqualTo(1);
        assertThat(res.getResults())
                .extracting(RankedProduct::getBrand)
                .containsExactly("Lenovo")
                .doesNotContain("Asus");
    }

    @Test
    @DisplayName("Tự động kích hoạt LLM Reranking cho truy vấn phủ định 'không lấy'")
    void shouldTriggerLlmRerankingForKhongLayQuery() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("laptop");
        criteria.setExcludedBrands(List.of("Asus"));
        criteria.setBudgetMax(25_000_000L);

        Product dell = buildProduct(2L, "Dell Inspiron 14", "Dell", 21_000_000L, "4.6");
        Product lenovo = buildProduct(3L, "Lenovo ThinkPad E14", "Lenovo", 22_000_000L, "4.7");

        when(queryParserService.parse("Laptop không lấy Asus dưới 25 triệu", "laptop"))
                .thenReturn(criteria);
        when(productRepository.findCandidates("laptop", null, null, 25_000_000L))
                .thenReturn(List.of(dell, lenovo));
        when(llmRerankingService.rerank(eq("Laptop không lấy Asus dưới 25 triệu"), anyList(), eq(5)))
                .thenAnswer(inv -> inv.getArgument(1));

        SearchRequest req = buildRequest("Laptop không lấy Asus dưới 25 triệu", 5);

        searchService.search(req, null);

        verify(llmRerankingService, times(1))
                .rerank(eq("Laptop không lấy Asus dưới 25 triệu"), anyList(), eq(5));
    }

    @Test
    @DisplayName("Sử dụng trọng số Admin từ DB khi criteria.weight* đều bằng null")
    void shouldUseAdminDatabaseWeightsWhenCriteriaHasNullWeights() {
        ExtractedCriteria neutralCriteria = new ExtractedCriteria();
        neutralCriteria.setCategoryCode("laptop");
        neutralCriteria.setRequiredSpecs(Map.of("ram", ">=16"));
        neutralCriteria.setWeightPrice(null);
        neutralCriteria.setWeightRating(null);
        neutralCriteria.setWeightSpec(null);

        Product cheapLaptop = buildProduct(1L, "Laptop Giá Mềm", "Acer", 12_000_000L, "3.5");
        Product highRatingLaptop = buildProduct(2L, "Laptop Rating Cao", "Dell", 28_000_000L, "5.0");

        when(queryParserService.parse("Laptop lập trình dưới 30 triệu", "laptop"))
                .thenReturn(neutralCriteria);
        when(productSpecRepository.findCandidatesWithSpecs(
                eq("laptop"), isNull(), isNull(), isNull(), anyMap()))
                .thenReturn(List.of(cheapLaptop, highRatingLaptop));
        when(categoryRepository.findWeightsByCategoryCode("laptop"))
                .thenReturn(Map.of("price", 0.80, "rating", 0.10, "spec_match", 0.10));

        SearchRequest req = buildRequest("Laptop lập trình dưới 30 triệu", 5);

        SearchResponse res = searchService.search(req, null);

        assertThat(res.getResults()).hasSize(2);
        assertThat(res.getResults().get(0).getProductId()).isEqualTo(1L);
    }

    private SearchRequest buildRequest(String queryText, int topK) {
        SearchRequest req = new SearchRequest();
        req.setQueryText(queryText);
        req.setTopK(topK);
        return req;
    }

    @Test
    @DisplayName("HIGH #4: Nhận diện chính xác ngành hàng phone vs laptop theo hãng/từ khóa tiếng lóng")
    void shouldDetectPhoneAndLaptopCategoriesAccurately() {
        assertThat(searchService.detectCategory("Xiaomi 14 Ultra dưới 30 triệu")).isEqualTo("phone");
        assertThat(searchService.detectCategory("đt pin trâu dưới 10 chai")).isEqualTo("phone");
        assertThat(searchService.detectCategory("OPPO Reno 12")).isEqualTo("phone");
        assertThat(searchService.detectCategory("Laptop Samsung Galaxy Book")).isEqualTo("laptop");
        assertThat(searchService.detectCategory("lap 15 củ học IT")).isEqualTo("laptop");
    }

    private Product buildProduct(Long id, String name, String brand, Long price, String rating) {
        return Product.builder()
                .id(id)
                .name(name)
                .brand(brand)
                .price(price)
                .avgRating(new BigDecimal(rating))
                .reviewCount(20)
                .specs(Map.of("ram", 16))
                .isActive(true)
                .build();
    }
}
