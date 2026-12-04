package com.shoppingagent.search;

import com.shoppingagent.shared.entity.Product;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
@DisplayName("SearchCategoryAndModelMatchTest — Nhận diện ngành hàng & lọc đúng model theo tên")
class SearchCategoryAndModelMatchTest {

    @Mock
    private QueryParserService queryParserService;
    @Mock
    private RankingService rankingService;
    @Mock
    private LLMRerankingService llmRerankingService;
    @Mock
    private com.shoppingagent.product.ProductRepository productRepository;
    @Mock
    private com.shoppingagent.product.ProductSpecRepository productSpecRepository;
    @Mock
    private com.shoppingagent.product.CategoryRepository categoryRepository;
    @Mock
    private SearchQueryRepository searchQueryRepository;
    @Mock
    private SearchResultRepository searchResultRepository;
    @Mock
    private com.shoppingagent.admin.UserRepository userRepository;

    @InjectMocks
    private SearchService searchService;

    private List<Product> samplePhones;
    private List<Product> sampleLaptops;

    @BeforeEach
    void setUp() {
        samplePhones = List.of(
                Product.builder().id(313L).name("Điện thoại Samsung Galaxy A07 4GB/64GB").brand("Samsung").price(3_690_000L).specs(Map.of()).build(),
                Product.builder().id(253L).name("Điện thoại Samsung Galaxy A17 5G 8GB/128GB").brand("Samsung").price(7_200_000L).specs(Map.of()).build(),
                Product.builder().id(232L).name("Điện thoại Samsung Galaxy S26 5G 12GB/256GB").brand("Samsung").price(21_490_000L).specs(Map.of()).build(),
                Product.builder().id(358L).name("Samsung Galaxy S26 Ultra 5G 12GB 256GB").brand("Samsung").price(29_290_000L).specs(Map.of()).build(),
                Product.builder().id(186L).name("Điện thoại Samsung Galaxy S26 FE 5G 8GB/128GB").brand("Samsung").price(16_490_000L).specs(Map.of()).build()
        );
        sampleLaptops = List.of(
                Product.builder().id(163L).name("Laptop MacBook Air M2 13 inch 16GB/256GB").brand("MacBook").price(21_490_000L).specs(Map.of()).build(),
                Product.builder().id(365L).name("MacBook Air M5 13 inch 2026 10CPU 10GPU 16GB 1TB").brand("MacBook").price(43_090_000L).specs(Map.of()).build(),
                Product.builder().id(364L).name("Macbook Pro 14 M5 10CPU/10GPU/16GB/1TB").brand("MacBook").price(51_990_000L).specs(Map.of()).build()
        );
    }

    @Test
    @DisplayName("detectCategory nhận diện chính xác 'phone' cho tên dòng/hãng điện thoại viết tắt")
    void shouldDetectPhoneCategoryForPhoneBrandsAndLines() {
        List<String> phoneQueries = List.of(
                "Galaxy S26",
                "đt pin trâu dưới 10 chai",
                "Redmi Note 15",
                "Xiaomi 15T Pro",
                "OPPO Reno",
                "Vivo",
                "Realme",
                "Honor",
                "Motorola 5G",
                "Nubia V80",
                "iPhone 18 Pro",
                "chụp ảnh đẹp dưới 10 triệu",
                "máy lướt TikTok Facebook pin trâu",
                "máy cho người lớn tuổi gọi Zalo",
                "máy cục gạch nghe gọi cơ bản"
        );
        for (String q : phoneQueries) {
            assertThat(searchService.detectCategory(q))
                    .as("Query '%s' should resolve to phone", q)
                    .isEqualTo("phone");
        }
    }

    @Test
    @DisplayName("detectCategory ưu tiên 'laptop' cho MacBook, Galaxy Book, RedmiBook, MagicBook, laptop chụp ảnh và mặc định")
    void shouldDetectLaptopCategoryIncludingOverridesAndDefault() {
        List<String> laptopQueries = List.of(
                "MacBook M5",
                "Samsung Galaxy Book 4",
                "Xiaomi RedmiBook",
                "Honor MagicBook",
                "laptop chụp ảnh thiết kế đồ họa",
                "laptop xem phim",
                "máy tính pin trâu",
                "laptop cho người lớn tuổi",
                "Acer Predator Helios Neo 16S PHN16S",
                "lap 15 củ học IT",
                ""
        );
        for (String q : laptopQueries) {
            assertThat(searchService.detectCategory(q))
                    .as("Query '%s' should resolve to laptop", q)
                    .isEqualTo("laptop");
        }
        assertThat(searchService.detectCategory(null)).isEqualTo("laptop");
    }

    @Test
    @DisplayName("filterByQueryModelTokens lọc đúng model 'Galaxy S26', 'Galaxy S26 Ultra', 'MacBook M5'")
    void shouldNarrowCandidatesWhenSpecificModelMentioned() {
        List<Product> s26 = searchService.filterByQueryModelTokens(samplePhones, "Galaxy S26");
        assertThat(s26).extracting(Product::getId)
                .containsExactlyInAnyOrder(232L, 358L, 186L);

        List<Product> s26Ultra = searchService.filterByQueryModelTokens(samplePhones, "Galaxy S26 Ultra");
        assertThat(s26Ultra).extracting(Product::getId)
                .containsExactly(358L);

        List<Product> macM5 = searchService.filterByQueryModelTokens(sampleLaptops, "MacBook M5");
        assertThat(macM5).extracting(Product::getId)
                .containsExactlyInAnyOrder(365L, 364L);
    }

    @Test
    @DisplayName("filterByQueryModelTokens giữ nguyên ứng viên cho truy vấn chung hoặc model không tồn tại")
    void shouldPreserveCandidatesForGenericQueriesOrUnknownModels() {
        assertThat(searchService.filterByQueryModelTokens(samplePhones, "điện thoại pin trâu dưới 10 triệu"))
                .hasSameSizeAs(samplePhones);
        assertThat(searchService.filterByQueryModelTokens(sampleLaptops, "laptop sinh viên RAM 16GB tầm 20 đến 25 triệu"))
                .hasSameSizeAs(sampleLaptops);
        assertThat(searchService.filterByQueryModelTokens(samplePhones, "Galaxy S99"))
                .hasSameSizeAs(samplePhones);
    }
}
