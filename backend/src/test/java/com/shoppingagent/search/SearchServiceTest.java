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
        when(llmRerankingService.rerank(anyString(), nullable(String.class), anyList(), anyInt()))
                .thenAnswer(inv -> inv.getArgument(2));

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
        when(llmRerankingService.rerank(eq("Laptop không lấy Asus dưới 25 triệu"), eq("laptop"), anyList(), eq(5)))
                .thenAnswer(inv -> inv.getArgument(2));

        SearchRequest req = buildRequest("Laptop không lấy Asus dưới 25 triệu", 5);

        searchService.search(req, null);

        verify(llmRerankingService, times(1))
                .rerank(eq("Laptop không lấy Asus dưới 25 triệu"), eq("laptop"), anyList(), eq(5));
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

    @Test
    @DisplayName("Điện thoại văn phòng: loại bỏ máy cục gạch Masstel/Nokia, giữ smartphone (kể cả iPhone thiếu RAM) và tự bật LLM rerank")
    void shouldFilterFeaturePhonesAndTriggerPersonaRerankForOfficePhoneQuery() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setTarget("office");
        criteria.setRequiredSpecs(Map.of("storage", ">=128", "battery", ">=4000"));

        Product masstel = Product.builder()
                .id(323L).name("Điện thoại Masstel IZI 10 4G Type-C").brand("Masstel")
                .price(430_000L).avgRating(new BigDecimal("4.60")).reviewCount(5)
                .specs(Map.of("battery", 1000, "chipset", "Unisoc UMS9117", "screen_size", 1.77))
                .isActive(true).build();
        Product motorola = Product.builder()
                .id(306L).name("Điện thoại Motorola Edge 60 Fusion 5G 8GB/256GB").brand("Motorola")
                .price(6_840_000L).avgRating(new BigDecimal("4.90")).reviewCount(35)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 256, "battery", 5500, "screen_size", 6.7, "refresh_rate", 120))
                .isActive(true).build();
        Product iphone17 = Product.builder()
                .id(185L).name("Điện thoại iPhone 17 256GB").brand("iPhone")
                .price(28_990_000L).avgRating(new BigDecimal("4.80")).reviewCount(30)
                .specs(Map.of("os", "iOS 26", "camera", 48, "battery", 5000, "storage", 256, "screen_size", 6.3, "refresh_rate", 120))
                .isActive(true).build();

        when(categoryRepository.findByCode("phone"))
                .thenReturn(Optional.of(Category.builder().id(2).code("phone").name("Điện thoại").build()));
        when(categoryRepository.findWeightsByCategoryCode("phone"))
                .thenReturn(Map.of("price", 0.30, "rating", 0.30, "spec_match", 0.40));
        when(queryParserService.parse("Điện thoại phù hợp cho dân văn phòng", "phone"))
                .thenReturn(criteria);
        when(productSpecRepository.findCandidatesWithSpecs(
                eq("phone"), isNull(), isNull(), isNull(), anyMap()))
                .thenReturn(List.of(masstel, motorola, iphone17));
        when(llmRerankingService.rerank(eq("Điện thoại phù hợp cho dân văn phòng"), eq("phone"), anyList(), eq(10)))
                .thenAnswer(inv -> inv.getArgument(2));

        SearchRequest req = buildRequest("Điện thoại phù hợp cho dân văn phòng", 10);
        SearchResponse res = searchService.search(req, null);

        assertThat(res.getTotalMatched()).isEqualTo(2);
        assertThat(res.getResults())
                .extracting(RankedProduct::getProductId)
                .containsExactlyInAnyOrder(306L, 185L)
                .doesNotContain(323L);
        verify(llmRerankingService, times(1))
                .rerank(eq("Điện thoại phù hợp cho dân văn phòng"), eq("phone"), anyList(), eq(10));
    }

    @Test
    @DisplayName("Persona rerank lỗi -> fallback an toàn về bảng xếp hạng MCDM không ném ngoại lệ")
    void shouldFallbackToMcdmWhenPersonaRerankingFails() {
        ExtractedCriteria criteria = new ExtractedCriteria();
        criteria.setCategoryCode("phone");
        criteria.setTarget("office");
        criteria.setRequiredSpecs(Map.of("storage", ">=128", "battery", ">=4000"));

        Product p1 = Product.builder()
                .id(10L).name("Điện thoại Motorola Edge 60 Fusion").brand("Motorola")
                .price(6_840_000L).avgRating(new BigDecimal("4.90")).reviewCount(30)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 256, "battery", 5500, "screen_size", 6.7))
                .isActive(true).build();
        Product p2 = Product.builder()
                .id(11L).name("Điện thoại Samsung Galaxy S26 FE").brand("Samsung")
                .price(15_840_000L).avgRating(new BigDecimal("4.70")).reviewCount(25)
                .specs(Map.of("os", "Android 16", "ram", 8, "storage", 128, "battery", 4900, "screen_size", 6.7))
                .isActive(true).build();

        when(categoryRepository.findByCode("phone"))
                .thenReturn(Optional.of(Category.builder().id(2).code("phone").name("Điện thoại").build()));
        when(categoryRepository.findWeightsByCategoryCode("phone"))
                .thenReturn(Map.of("price", 0.30, "rating", 0.30, "spec_match", 0.40));
        when(queryParserService.parse("Điện thoại văn phòng", "phone")).thenReturn(criteria);
        when(productSpecRepository.findCandidatesWithSpecs(eq("phone"), isNull(), isNull(), isNull(), anyMap()))
                .thenReturn(List.of(p1, p2));
        when(llmRerankingService.rerank(anyString(), eq("phone"), anyList(), anyInt()))
                .thenThrow(new RuntimeException("Gemini timeout"));

        SearchResponse res = searchService.search(buildRequest("Điện thoại văn phòng", 5), null);
        assertThat(res.getResults()).hasSize(2);
        assertThat(res.getResults().get(0).getProductId()).isEqualTo(10L);
    }

    @Test
    @DisplayName("Giữ nguyên điện thoại cục gạch cho nhu cầu cơ bản ('basic') hoặc safety fallback, nhưng loại cục gạch với người lớn tuổi dùng YouTube/Zalo ('elderly')")
    void shouldRetainFeaturePhonesForBasicAndFilterOutForElderlySmartphoneUsers() {
        Product masstel = Product.builder()
                .id(323L).name("Điện thoại Masstel IZI 10 4G Type-C").brand("Masstel")
                .price(430_000L).avgRating(new BigDecimal("4.60")).reviewCount(5)
                .specs(Map.of("battery", 1000, "screen_size", 1.77))
                .isActive(true).build();
        Product nokia = Product.builder()
                .id(315L).name("Điện thoại Nokia 105 4G Pro").brand("Nokia")
                .price(780_000L).avgRating(new BigDecimal("4.70")).reviewCount(10)
                .specs(Map.of("os", "Series 30+", "battery", 1450, "screen_size", 1.77))
                .isActive(true).build();
        Product elderlySmartphone = Product.builder()
                .id(251L).name("Điện thoại realme C85 8GB/128GB").brand("realme")
                .price(6_140_000L).avgRating(new BigDecimal("4.60")).reviewCount(25)
                .specs(Map.of("os", "Android 15", "ram", 8, "storage", 128, "battery", 7000, "screen_size", 6.8))
                .isActive(true).build();

        ExtractedCriteria basicCriteria = new ExtractedCriteria();
        basicCriteria.setCategoryCode("phone");
        basicCriteria.setTarget("basic");
        basicCriteria.setBudgetMax(1_000_000L);

        List<Product> basicPool = searchService.filterFeaturePhones(
                List.of(masstel, nokia), "Điện thoại cục gạch cho người già dưới 1 triệu", basicCriteria, "phone");
        assertThat(basicPool).hasSize(2);

        ExtractedCriteria elderlySmartphoneCriteria = new ExtractedCriteria();
        elderlySmartphoneCriteria.setCategoryCode("phone");
        elderlySmartphoneCriteria.setTarget("elderly");

        List<Product> elderlyPool = searchService.filterFeaturePhones(
                List.of(masstel, nokia, elderlySmartphone),
                "Điện thoại cho người lớn tuổi xem YouTube gọi Zalo",
                elderlySmartphoneCriteria,
                "phone");
        assertThat(elderlyPool).containsExactly(elderlySmartphone);

        ExtractedCriteria nokiaCriteria = new ExtractedCriteria();
        nokiaCriteria.setCategoryCode("phone");
        nokiaCriteria.setBrand("Nokia");

        List<Product> safetyPool = searchService.filterFeaturePhones(
                List.of(nokia), "Điện thoại Nokia bền bỉ", nokiaCriteria, "phone");
        assertThat(safetyPool).containsExactly(nokia);
    }

    @Test
    @DisplayName("filterBy5GIfRequested lọc đúng máy 5G (gồm cả iPhone đời mới không ghi '5G' ở tên)")
    void shouldFilter5GPhonesIncludingModernIphones() {
        Product phone4g = Product.builder()
                .id(1L).name("Điện thoại OPPO A6c 4GB/64GB").brand("OPPO")
                .price(4_240_000L).specs(Map.of("chipset", "Unisoc T7250")).build();
        Product phone5g = Product.builder()
                .id(2L).name("Điện thoại Samsung Galaxy A17 5G 8GB/128GB").brand("Samsung")
                .price(6_300_000L).specs(Map.of("chipset", "Exynos 1330")).build();
        Product iphone17 = Product.builder()
                .id(3L).name("Điện thoại iPhone 17 256GB").brand("iPhone")
                .price(28_990_000L).specs(Map.of("chipset", "Apple A19 6 nhân")).build();

        List<Product> filtered = searchService.filterBy5GIfRequested(
                List.of(phone4g, phone5g, iphone17), "Điện thoại 5G pin trâu", "phone");
        assertThat(filtered).extracting(Product::getId).containsExactlyInAnyOrder(2L, 3L);
    }

    @Test
    @DisplayName("buildStratifiedRerankPool đảm bảo đa dạng thương hiệu ở top đầu và có đại diện phân khúc giá trung/cao")
    void shouldIncludeMidAndUpperPriceTiersAndBrandDiversityInStratifiedRerankPool() {
        List<RankedProduct> fullRanked = new java.util.ArrayList<>();
        // 8 máy đầu cùng thương hiệu Samsung, sau đó là các hãng khác để kiểm chứng lọc đa dạng hãng ở top 10
        for (int i = 1; i <= 8; i++) {
            fullRanked.add(RankedProduct.builder()
                    .productId((long) i).name("Samsung #" + i).brand("Samsung")
                    .price(4_000_000L + i * 200_000L).score(0.95 - i * 0.01).rankPosition(i).build());
        }
        String[] otherBrands = {"Motorola", "HONOR", "Xiaomi", "realme", "OPPO"};
        for (int i = 0; i < 12; i++) {
            fullRanked.add(RankedProduct.builder()
                    .productId(10L + i).name("Other #" + i).brand(otherBrands[i % otherBrands.length])
                    .price(5_000_000L + i * 300_000L).score(0.86 - i * 0.01).rankPosition(9 + i).build());
        }
        fullRanked.add(RankedProduct.builder()
                .productId(100L).name("Midrange Flagship").brand("Vivo")
                .price(15_000_000L).score(0.70).rankPosition(21).build());
        fullRanked.add(RankedProduct.builder()
                .productId(101L).name("Premium Pro").brand("iPhone")
                .price(32_000_000L).score(0.65).rankPosition(22).build());

        List<RankedProduct> pool = searchService.buildStratifiedRerankPool(fullRanked, 16);

        assertThat(pool).hasSize(16);
        assertThat(pool).extracting(RankedProduct::getProductId).contains(100L, 101L);
        long samsungInHead = pool.subList(0, 10).stream()
                .filter(rp -> "Samsung".equals(rp.getBrand()))
                .count();
        assertThat(samsungInHead).isLessThanOrEqualTo(2);
    }

    private SearchRequest buildRequest(String queryText, int topK) {
        SearchRequest req = new SearchRequest();
        req.setQueryText(queryText);
        req.setTopK(topK);
        return req;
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
