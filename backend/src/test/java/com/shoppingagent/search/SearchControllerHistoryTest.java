package com.shoppingagent.search;

import com.shoppingagent.shared.security.UserPrincipal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("SearchController — Kiểm thử xóa lịch sử tìm kiếm theo user đã xác thực")
class SearchControllerHistoryTest {

    @Mock
    private SearchService searchService;

    @Mock
    private SearchQueryRepository searchQueryRepository;

    @Test
    @DisplayName("DELETE /search/history trả về 204 No Content và gọi detachUserHistory khi có JWT principal")
    void shouldDetachHistoryAndReturn204WhenAuthenticated() {
        SearchController controller = new SearchController(searchService, searchQueryRepository);
        UserPrincipal principal = UserPrincipal.builder()
                .id(42)
                .username("tester")
                .email("tester@example.com")
                .role("USER")
                .sessionId(100L)
                .build();

        ResponseEntity<Void> response = controller.clearSearchHistory(principal);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(searchQueryRepository, times(1)).detachUserHistory(42);
    }

    @Test
    @DisplayName("DELETE /search/history trả về 401 Unauthorized khi chưa đăng nhập (principal null)")
    void shouldReturn401WhenUnauthenticated() {
        SearchController controller = new SearchController(searchService, searchQueryRepository);

        ResponseEntity<Void> response = controller.clearSearchHistory(null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(searchQueryRepository);
    }
}
