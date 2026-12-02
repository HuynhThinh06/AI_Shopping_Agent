package com.shoppingagent.search;

import com.shoppingagent.audit.AuditLogService;
import com.shoppingagent.product.*;
import com.shoppingagent.product.dto.CategoryDTO;
import com.shoppingagent.product.dto.ProductDetailDTO;
import com.shoppingagent.review.ReviewController;
import com.shoppingagent.review.ReviewService;
import com.shoppingagent.review.SummarizerService;
import com.shoppingagent.review.dto.ReviewCreateRequest;
import com.shoppingagent.search.dto.SearchRequest;
import com.shoppingagent.search.dto.SearchResponse;
import com.shoppingagent.shared.entity.Category;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.security.UserPrincipal;
import com.shoppingagent.shared.service.CloudinaryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("Search & Catalog Security — Chống IDOR, chặn lộ sản phẩm/ngành hàng ẩn và xác thực Review")
class SearchControllerSecurityTest {

    @Mock private SearchService searchService;
    @Mock private SearchQueryRepository searchQueryRepository;

    @Mock private ProductService mockProductService;
    @Mock private ProductRepository productRepository;
    @Mock private CategoryRepository categoryRepository;
    @Mock private ProductImageRepository productImageRepository;
    @Mock private CloudinaryService cloudinaryService;
    @Mock private AuditLogService auditLogService;
    @Mock private CategoryAttributeRepository categoryAttributeRepository;
    @Mock private CategoryFacetService categoryFacetService;
    @Mock private ReviewService reviewService;
    @Mock private SummarizerService summarizerService;

    @Test
    @DisplayName("HIGH #1a: POST /search bỏ qua userId/userEmail giả mạo từ body, chỉ lấy danh tính từ UserPrincipal")
    void shouldIgnoreSpoofedUserIdentityInSearchPost() {
        SearchController controller = new SearchController(searchService, searchQueryRepository);
        SearchRequest req = new SearchRequest();
        req.setQueryText("laptop dell");
        req.setUserId(999L);
        req.setUserEmail("admin@shoppingagent.com");

        when(searchService.search(eq(req), isNull())).thenReturn(SearchResponse.builder().totalMatched(0).build());
        controller.search(req, null);
        verify(searchService).search(req, null);

        UserPrincipal loggedInUser = new UserPrincipal(18, "qa_user", "qa@example.com", "user");
        when(searchService.search(eq(req), eq(18L))).thenReturn(SearchResponse.builder().totalMatched(0).build());
        controller.search(req, loggedInUser);
        verify(searchService).search(req, 18L);
    }

    @Test
    @DisplayName("HIGH #1b: GET /search/history trả 401 nếu chưa đăng nhập, 403 nếu user thường xem lịch sử người khác")
    void shouldEnforceAuthAndOwnershipOnSearchHistory() {
        SearchController controller = new SearchController(searchService, searchQueryRepository);

        ResponseEntity<List<Map<String, Object>>> unauthRes = controller.getSearchHistory("admin@shoppingagent.com", null, null, null);
        assertThat(unauthRes.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        UserPrincipal normalUser = new UserPrincipal(18, "qa_user", "qa@example.com", "user");
        ResponseEntity<List<Map<String, Object>>> idorByEmail = controller.getSearchHistory("admin@shoppingagent.com", null, null, normalUser);
        assertThat(idorByEmail.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<List<Map<String, Object>>> idorById = controller.getSearchHistory(null, 2, null, normalUser);
        assertThat(idorById.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        when(searchQueryRepository.findTop20ByUserIdOrderByCreatedAtDesc(18)).thenReturn(List.of());
        ResponseEntity<List<Map<String, Object>>> ownHistory = controller.getSearchHistory("qa@example.com", 18, null, normalUser);
        assertThat(ownHistory.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(searchQueryRepository).findTop20ByUserIdOrderByCreatedAtDesc(18);
    }

    @Test
    @DisplayName("HIGH #2a: ProductController & CategoryController chặn includeInactive=true với Guest/User thường")
    void shouldClampIncludeInactiveForNonAdmins() {
        ProductController productController = new ProductController(mockProductService);
        when(mockProductService.searchProducts(any(), any(), any(), any(), anyInt(), anyInt(), eq(false)))
                .thenReturn(Page.empty());

        UserPrincipal normalUser = new UserPrincipal(18, "qa_user", "qa@example.com", "user");
        productController.searchProducts("laptop", null, null, null, 0, 20, true, null);
        productController.searchProducts("laptop", null, null, null, 0, 20, true, normalUser);
        verify(mockProductService, times(2)).searchProducts("laptop", null, null, null, 0, 20, false);

        UserPrincipal adminUser = new UserPrincipal(2, "admin", "admin@shoppingagent.com", "admin");
        when(mockProductService.searchProducts(any(), any(), any(), any(), anyInt(), anyInt(), eq(true)))
                .thenReturn(Page.empty());
        productController.searchProducts("laptop", null, null, null, 0, 20, true, adminUser);
        verify(mockProductService).searchProducts("laptop", null, null, null, 0, 20, true);

        CategoryController categoryController = new CategoryController(
                categoryRepository, categoryAttributeRepository, categoryFacetService, auditLogService);
        Category activeCat = Category.builder().id(1).code("laptop").name("Laptop").isActive(true).build();
        Category inactiveCat = Category.builder().id(3).code("tablet").name("Tablet").isActive(false).build();
        when(categoryRepository.findAll()).thenReturn(List.of(activeCat, inactiveCat));
        when(categoryAttributeRepository.findByCategoryIdOrderByDisplayOrderAscIdAsc(anyInt())).thenReturn(List.of());

        ResponseEntity<List<CategoryDTO>> guestCats = categoryController.getCategories(true, null);
        assertThat(guestCats.getBody()).extracting(CategoryDTO::getCode).containsExactly("laptop");

        ResponseEntity<List<CategoryDTO>> adminCats = categoryController.getCategories(true, adminUser);
        assertThat(adminCats.getBody()).extracting(CategoryDTO::getCode).containsExactly("laptop", "tablet");
    }

    @Test
    @DisplayName("HIGH #2b: ProductService.getById ẩn sản phẩm isActive=false hoặc thuộc ngành hàng đã ẩn với Guest")
    void shouldHideInactiveProductAndInactiveCategoryFromPublicDetailAndCompare() {
        ProductService service = new ProductService(
                productRepository, categoryRepository, productImageRepository, cloudinaryService, auditLogService);

        Category activeCat = Category.builder().id(1).code("laptop").name("Laptop").isActive(true).build();
        Category inactiveCat = Category.builder().id(3).code("tablet").name("Tablet").isActive(false).build();

        Product hiddenProduct = Product.builder().id(10L).name("Hidden Laptop").category(activeCat).isActive(false).build();
        Product hiddenCatProduct = Product.builder().id(11L).name("Tablet X").category(inactiveCat).isActive(true).build();

        when(productRepository.findDetailById(10L)).thenReturn(Optional.of(hiddenProduct));
        when(productRepository.findDetailById(11L)).thenReturn(Optional.of(hiddenCatProduct));

        assertThatThrownBy(() -> service.getById(10L, false)).isInstanceOf(ProductNotFoundException.class);
        assertThatThrownBy(() -> service.getById(11L, false)).isInstanceOf(ProductNotFoundException.class);

        ProductDetailDTO adminDetail = service.getById(10L, true);
        assertThat(adminDetail.getId()).isEqualTo(10L);

        when(productRepository.findByIdIn(List.of(10L, 11L))).thenReturn(List.of(hiddenProduct, hiddenCatProduct));
        assertThat(service.getProductsForComparison(List.of(10L, 11L), false)).isEmpty();
    }

    @Test
    @DisplayName("HIGH #3: ReviewController từ chối 401 nếu chưa đăng nhập và truyền principal userId khi đã đăng nhập")
    void shouldRequirePrincipalOnCreateReview() {
        ReviewController reviewController = new ReviewController(reviewService, summarizerService);
        ReviewCreateRequest req = new ReviewCreateRequest();
        req.setReviewerName("Tester");
        req.setContent("Đánh giá chi tiết sản phẩm dùng rất mượt.");
        req.setRating((short) 5);

        var unauth = reviewController.createReview(1L, req, null);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(reviewService);

        UserPrincipal user = new UserPrincipal(18, "qa_user", "qa@example.com", "user");
        reviewController.createReview(1L, req, user);
        verify(reviewService).createReview(1L, req, 18);
    }
}
