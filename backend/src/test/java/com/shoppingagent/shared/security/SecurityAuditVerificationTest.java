package com.shoppingagent.shared.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppingagent.admin.AdminController;
import com.shoppingagent.auth.AuthController;
import com.shoppingagent.auth.AuthService;
import com.shoppingagent.auth.EmailService;
import com.shoppingagent.auth.dto.AuthResponse;
import com.shoppingagent.favorite.FavoriteService;
import com.shoppingagent.product.CategoryAttributeRepository;
import com.shoppingagent.product.CategoryController;
import com.shoppingagent.product.CategoryRepository;
import com.shoppingagent.product.ProductController;
import com.shoppingagent.product.ProductNotFoundException;
import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.product.ProductService;
import com.shoppingagent.review.ReviewController;
import com.shoppingagent.review.ReviewService;
import com.shoppingagent.review.SummarizerService;
import com.shoppingagent.search.SearchController;
import com.shoppingagent.search.SearchQueryRepository;
import com.shoppingagent.search.SearchService;
import com.shoppingagent.search.dto.SearchRequest;
import com.shoppingagent.seed.SeedController;
import com.shoppingagent.seed.SeedService;
import com.shoppingagent.shared.entity.Category;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.User;
import com.shoppingagent.shared.exception.TooManyRequestsException;
import com.shoppingagent.shared.service.CloudinaryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@DisplayName("SecurityAuditVerificationTest — Kiểm thử xác minh khắc phục toàn bộ lỗ hổng bảo mật")
class SecurityAuditVerificationTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ── 1. IDOR & Search Security ───────────────────────────────────────────

    @Test
    @DisplayName("1.1 IDOR Search History: Chỉ truy vấn theo principal.getId(), từ chối khi chưa đăng nhập")
    void shouldEnforceOwnershipOnSearchHistory() {
        SearchService searchService = mock(SearchService.class);
        SearchQueryRepository queryRepo = mock(SearchQueryRepository.class);
        SearchController controller = new SearchController(searchService, queryRepo);

        // Chưa đăng nhập -> 401
        ResponseEntity<?> unauthRes = controller.getSearchHistory(null);
        assertThat(unauthRes.getStatusCode().value()).isEqualTo(401);

        // Đã đăng nhập với userId = 42 -> chỉ gọi queryRepo với userId = 42
        UserPrincipal principal = UserPrincipal.builder().id(42).username("alice").role("user").build();
        when(queryRepo.findTop20ByUserIdOrderByCreatedAtDesc(42)).thenReturn(Collections.emptyList());

        ResponseEntity<?> okRes = controller.getSearchHistory(principal);
        assertThat(okRes.getStatusCode().value()).isEqualTo(200);
        verify(queryRepo, times(1)).findTop20ByUserIdOrderByCreatedAtDesc(42);
        verifyNoMoreInteractions(queryRepo);
    }

    @Test
    @DisplayName("1.2 Search Controller: Không nhận userId/userEmail từ body & áp dụng Rate Limit")
    void shouldBindPrincipalUserIdAndRateLimitSearch() {
        SearchService searchService = mock(SearchService.class);
        SearchQueryRepository queryRepo = mock(SearchQueryRepository.class);
        SearchController controller = new SearchController(searchService, queryRepo);

        RateLimiterService rateLimiter = new RateLimiterService();
        ClientIpResolver ipResolver = new ClientIpResolver();
        ReflectionTestUtils.setField(controller, "rateLimiterService", rateLimiter);
        ReflectionTestUtils.setField(controller, "clientIpResolver", ipResolver);

        UserPrincipal principal = UserPrincipal.builder().id(7).username("bob").role("user").build();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("198.51.100.10");

        SearchRequest searchReq = new SearchRequest();
        searchReq.setQueryText("Laptop văn phòng dưới 20 triệu");

        // 15 lần đầu thành công và truyền đúng userId=7L
        for (int i = 0; i < 15; i++) {
            controller.search(searchReq, principal, req);
        }
        verify(searchService, times(15)).search(any(SearchRequest.class), eq(7L));

        // Lần thứ 16 bị chặn 429 TooManyRequestsException
        assertThatThrownBy(() -> controller.search(searchReq, principal, req))
                .isInstanceOf(TooManyRequestsException.class);
    }

    // ── 2. OTP Bypass, AuthResponse JSON & Cookie Security ──────────────────

    @Test
    @DisplayName("2.1 AuthController: Đã loại bỏ endpoint /auth/register bypass OTP")
    void shouldNotExposeDirectRegisterEndpoint() {
        boolean hasDirectRegister = Arrays.stream(AuthController.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(PostMapping.class))
                .anyMatch(m -> Arrays.asList(m.getAnnotation(PostMapping.class).value()).contains("/register"));

        assertThat(hasDirectRegister).isFalse();
    }

    @Test
    @DisplayName("2.2 AuthResponse: Tuyệt đối không serialize refreshToken ra JSON response body")
    void shouldNeverSerializeRefreshTokenIntoJsonBody() throws Exception {
        AuthResponse response = AuthResponse.builder()
                .token("access-jwt")
                .accessToken("access-jwt")
                .refreshToken("super-secret-refresh-token-value")
                .expiresIn(900L)
                .build();

        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(response);

        assertThat(json).contains("access-jwt");
        assertThat(json).doesNotContain("refreshToken");
        assertThat(json).doesNotContain("super-secret-refresh-token-value");
    }

    @Test
    @DisplayName("2.3 AuthController Cookie: Set HttpOnly, Secure=true, SameSite=Lax, Path=/api/auth")
    void shouldSetHardenedRefreshTokenCookie() {
        AuthService authService = mock(AuthService.class);
        AuthController controller = new AuthController(authService);
        ReflectionTestUtils.setField(controller, "cookieSecure", true);
        ReflectionTestUtils.setField(controller, "cookieSameSite", "Lax");

        when(authService.login(any(), any())).thenReturn(AuthResponse.builder()
                .accessToken("acc")
                .refreshToken("raw-rt-secret")
                .build());

        MockHttpServletRequest req = new MockHttpServletRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();

        controller.login(new com.shoppingagent.auth.dto.LoginRequest("user", "Pass1234"), req, res);

        String setCookie = res.getHeader("Set-Cookie");
        assertThat(setCookie).isNotBlank();
        assertThat(setCookie).contains("refreshToken=raw-rt-secret");
        assertThat(setCookie).contains("HttpOnly");
        assertThat(setCookie).contains("Secure");
        assertThat(setCookie).contains("SameSite=Lax");
        assertThat(setCookie).contains("Path=/api/auth");
    }

    @Test
    @DisplayName("2.4 EmailService: Ở chế độ Production (logPlaintextOtp=false) phải báo lỗi thật khi chưa cấu hình SMTP")
    void shouldFailClosedInEmailServiceWhenPlaintextLoggingDisabled() {
        EmailService emailService = new EmailService();
        ReflectionTestUtils.setField(emailService, "logPlaintextOtp", false);
        ReflectionTestUtils.setField(emailService, "fromEmail", "");

        assertThatThrownBy(() -> emailService.sendOtpEmail("user@example.com", "123456", "Đăng ký"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("email xác thực");
    }

    // ── 3. RTR Theft Detection & Instant Session Revocation ─────────────────

    @Test
    @DisplayName("3.1 RTR Theft Detection: AuthService.refreshToken có noRollbackFor SecurityException")
    void shouldPreserveTheftRevocationAcrossSecurityException() throws NoSuchMethodException {
        Method refreshMethod = AuthService.class.getMethod("refreshToken", String.class, jakarta.servlet.http.HttpServletRequest.class);
        Transactional tx = refreshMethod.getAnnotation(Transactional.class);

        assertThat(tx).isNotNull();
        assertThat(Arrays.asList(tx.noRollbackFor())).contains(SecurityException.class);
    }

    @Test
    @DisplayName("3.2 Instant Session Revocation: JwtAuthenticationFilter từ chối JWT hợp lệ khi phiên đã bị thu hồi")
    void shouldRejectValidJwtImmediatelyWhenSessionIsRevoked() throws Exception {
        JwtTokenProvider tokenProvider = new JwtTokenProvider();
        ReflectionTestUtils.setField(tokenProvider, "jwtSecret", "valid-test-secret-key-with-at-least-256-bits-entropy-2026!!");
        ReflectionTestUtils.setField(tokenProvider, "jwtExpirationMs", 900_000L);
        tokenProvider.init();

        User user = User.builder().id(5).username("alice").email("alice@test.vn").role("user").isActive(true).build();
        String jwtWithSid = tokenProvider.generateToken(user, 777L);

        UserAuthCacheService userCache = mock(UserAuthCacheService.class);
        SessionAuthCacheService sessionCache = mock(SessionAuthCacheService.class);
        when(sessionCache.isSessionActive(777L)).thenReturn(false); // Đã logout hoặc bị thu hồi từ xa

        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(tokenProvider, userCache, sessionCache);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + jwtWithSid);
        MockHttpServletResponse res = new MockHttpServletResponse();

        SecurityContextHolder.clearContext();
        filter.doFilterInternal(req, res, new MockFilterChain());

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(sessionCache, times(1)).isSessionActive(777L);
    }

    // ── 4. RBAC, Inactive Product/Category Leak & @PreAuthorize ─────────────

    @Test
    @DisplayName("4.1 Chặn người dùng thường/khách truy cập includeInactive=true và sản phẩm ẩn")
    void shouldBlockNonAdminFromInactiveProductsAndCategories() {
        ProductService productService = mock(ProductService.class);
        ProductController productController = new ProductController(productService);

        CategoryRepository catRepo = mock(CategoryRepository.class);
        CategoryAttributeRepository catAttrRepo = mock(CategoryAttributeRepository.class);
        CategoryController categoryController = new CategoryController(catRepo, catAttrRepo, null, null);

        // User thường -> chặn includeInactive = true
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user1", null, List.of(new SimpleGrantedAuthority("ROLE_USER")))
        );

        assertThatThrownBy(() -> productController.searchProducts(null, null, null, null, 0, 20, true))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> categoryController.getCategories(true))
                .isInstanceOf(AccessDeniedException.class);

        // Chặn compare > 20 sản phẩm
        List<Long> tooManyIds = java.util.stream.LongStream.rangeClosed(1, 21).boxed().toList();
        assertThatThrownBy(() -> productController.compareProducts(tooManyIds))
                .isInstanceOf(IllegalArgumentException.class);

        // Admin -> được phép
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")))
        );
        when(catRepo.findAll()).thenReturn(List.of(Category.builder().id(1).code("laptop").name("Laptop").isActive(false).build()));

        productController.searchProducts(null, null, null, null, 0, 20, true);
        verify(productService).searchProducts(null, null, null, null, 0, 20, true);
        assertThat(categoryController.getCategories(true).getBody()).hasSize(1);
    }

    @Test
    @DisplayName("4.2 ProductService.getById(id, false) ẩn sản phẩm isActive=false với người dùng thường")
    void shouldHideInactiveProductDetailFromNonAdmin() {
        ProductRepository productRepo = mock(ProductRepository.class);
        ProductService productService = new ProductService(productRepo, null, null, null, null);

        Product inactive = Product.builder().id(99L).name("Hidden Laptop").price(1000L).isActive(false).build();
        when(productRepo.findDetailById(99L)).thenReturn(Optional.of(inactive));

        assertThatThrownBy(() -> productService.getById(99L, false))
                .isInstanceOf(ProductNotFoundException.class);

        assertThat(productService.getById(99L, true).getName()).isEqualTo("Hidden Laptop");
    }

    @Test
    @DisplayName("4.3 Defense-in-Depth: Kiểm tra @PreAuthorize và @Profile(\"dev\") trên Admin/Seed/Product/Category")
    void shouldVerifyMethodSecurityAndDevProfileAnnotations() {
        assertThat(AdminController.class.getAnnotation(PreAuthorize.class).value()).isEqualTo("hasRole('ADMIN')");
        assertThat(SeedController.class.getAnnotation(PreAuthorize.class).value()).isEqualTo("hasRole('ADMIN')");
        assertThat(SeedController.class.getAnnotation(Profile.class).value()).containsExactly("dev");
        assertThat(SeedService.class.getAnnotation(Profile.class).value()).containsExactly("dev");

        long productAdminAnnotated = Arrays.stream(ProductController.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(PreAuthorize.class))
                .filter(m -> "hasRole('ADMIN')".equals(m.getAnnotation(PreAuthorize.class).value()))
                .count();
        assertThat(productAdminAnnotated).isEqualTo(5); // 2 POST + 2 PUT + 1 DELETE

        long categoryAdminAnnotated = Arrays.stream(CategoryController.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(PreAuthorize.class))
                .filter(m -> "hasRole('ADMIN')".equals(m.getAnnotation(PreAuthorize.class).value()))
                .count();
        assertThat(categoryAdminAnnotated).isEqualTo(6);
    }

    @Test
    @DisplayName("4.4 ReviewController: Từ chối POST /reviews khi chưa đăng nhập")
    void shouldRejectUnauthenticatedReviewSubmission() {
        ReviewController controller = new ReviewController(mock(ReviewService.class), mock(SummarizerService.class));
        com.shoppingagent.review.dto.ReviewCreateRequest req = new com.shoppingagent.review.dto.ReviewCreateRequest();
        req.setContent("Đánh giá hợp lệ");
        req.setRating((short) 5);

        ResponseEntity<?> res = controller.createReview(1L, req, null);
        assertThat(res.getStatusCode().value()).isEqualTo(401);
    }

    // ── 5. IP Spoofing & CORS Hardening ─────────────────────────────────────

    @Test
    @DisplayName("5.1 ClientIpResolver: Chặn X-Forwarded-For spoofing khi untrusted proxy hoặc tắt trust")
    void shouldIgnoreSpoofedXForwardedForHeader() {
        ClientIpResolver resolver = new ClientIpResolver();
        ReflectionTestUtils.setField(resolver, "trustForwardedHeaders", false);
        ReflectionTestUtils.setField(resolver, "trustedProxies", List.of("127.0.0.1"));

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("203.0.113.50");
        req.addHeader("X-Forwarded-For", "1.2.3.4");

        // Khi tắt trustForwardedHeaders -> trả remoteAddr thật
        assertThat(resolver.resolveClientIp(req)).isEqualTo("203.0.113.50");

        // Khi bật trustForwardedHeaders nhưng remoteAddr là IP public không tin cậy -> vẫn trả remoteAddr thật
        ReflectionTestUtils.setField(resolver, "trustForwardedHeaders", true);
        assertThat(resolver.resolveClientIp(req)).isEqualTo("203.0.113.50");

        // Khi đi qua proxy tin cậy (127.0.0.1) với chuỗi XFF bị chèn IP giả ở đầu: "fake, realClient, 10.0.0.2"
        MockHttpServletRequest proxiedReq = new MockHttpServletRequest();
        proxiedReq.setRemoteAddr("127.0.0.1");
        proxiedReq.addHeader("X-Forwarded-For", "9.9.9.9, 198.51.100.77, 10.0.0.2");
        assertThat(resolver.resolveClientIp(proxiedReq)).isEqualTo("198.51.100.77");
    }

    @Test
    @DisplayName("5.2 CORS: Từ chối cấu hình wildcard '*' và xóa bỏ WebCorsConfig")
    void shouldRejectWildcardCorsOriginAndVerifyWebCorsConfigRemoved() {
        SecurityConfig config = new SecurityConfig(mock(JwtAuthenticationFilter.class));
        ReflectionTestUtils.setField(config, "allowedOrigins", List.of("*"));

        assertThatThrownBy(config::corsConfigurationSource)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("wildcard '*'");

        ReflectionTestUtils.setField(config, "allowedOrigins", List.of("https://app.example.com"));
        var source = config.corsConfigurationSource();
        var corsConfig = source.getCorsConfiguration(new MockHttpServletRequest());
        assertThat(corsConfig).isNotNull();
        assertThat(corsConfig.getAllowedOrigins()).containsExactly("https://app.example.com");

        assertThatThrownBy(() -> Class.forName("com.shoppingagent.shared.config.WebCorsConfig"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    // ── 6. URL Validation, Upload Magic Bytes & Dead Code Removal ───────────

    @Test
    @DisplayName("6.1 UrlValidator: Chặn javascript:, data:, vbscript: và chỉ cho phép http/https")
    void shouldRejectDangerousUrlSchemes() {
        assertThat(UrlValidator.isValidHttpUrl("https://thegioididong.com/laptop/abc")).isTrue();
        assertThat(UrlValidator.isValidHttpUrl("http://example.com/img.png")).isTrue();

        assertThat(UrlValidator.isValidHttpUrl("javascript:alert(1)")).isFalse();
        assertThat(UrlValidator.isValidHttpUrl("data:text/html,<script>alert(1)</script>")).isFalse();
        assertThat(UrlValidator.isValidHttpUrl("vbscript:msgbox(1)")).isFalse();
        assertThat(UrlValidator.isValidHttpUrl("file:///etc/passwd")).isFalse();

        assertThatThrownBy(() -> UrlValidator.validateOptionalHttpUrl("javascript:alert(1)", "productUrl"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("6.2 CloudinaryService: Chặn file SVG/HTML giả mạo đuôi PNG bằng kiểm tra Magic Bytes")
    void shouldValidateImageMagicBytesBeforeUpload() throws Exception {
        CloudinaryService service = new CloudinaryService(null);

        // SVG / XSS giả mạo Content-Type image/png
        MockMultipartFile fakePng = new MockMultipartFile(
                "file", "xss.png", "image/png",
                "<svg onload=alert(1)></svg>".getBytes(StandardCharsets.UTF_8)
        );
        assertThatThrownBy(() -> service.validateImageFile(fakePng))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("không khớp định dạng ảnh hợp lệ");

        // Content-Type image/svg+xml bị từ chối
        MockMultipartFile svgFile = new MockMultipartFile(
                "file", "icon.svg", "image/svg+xml",
                "<svg></svg>".getBytes(StandardCharsets.UTF_8)
        );
        assertThatThrownBy(() -> service.validateImageFile(svgFile))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Định dạng ảnh không hợp lệ");

        // PNG magic bytes hợp lệ được chấp nhận
        byte[] validPngHeader = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        MockMultipartFile realPng = new MockMultipartFile("file", "valid.png", "image/png", validPngHeader);
        service.validateImageFile(realPng);
    }

    @Test
    @DisplayName("6.3 FavoriteService: Đã loại bỏ hoàn toàn dead code resolveUser tự cấp quyền admin")
    void shouldNotContainDangerousResolveUserMethodInFavoriteService() {
        boolean hasResolveUser = Arrays.stream(FavoriteService.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("resolveUser"));
        assertThat(hasResolveUser).isFalse();
    }
}
