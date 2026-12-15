package com.shoppingagent.search;

import com.shoppingagent.search.dto.SearchRequest;
import com.shoppingagent.search.dto.SearchResponse;
import com.shoppingagent.shared.entity.SearchQuery;
import com.shoppingagent.shared.exception.TooManyRequestsException;
import com.shoppingagent.shared.security.ClientIpResolver;
import com.shoppingagent.shared.security.RateLimiterService;
import com.shoppingagent.shared.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/search")
@RequiredArgsConstructor
@Tag(name = "Search", description = "Tìm kiếm và xếp hạng sản phẩm bằng ngôn ngữ tự nhiên")
public class SearchController {

    private static final int SEARCH_MAX_PER_MIN = 15;
    private static final long SEARCH_WINDOW_MS = 60_000L;

    private final SearchService searchService;
    private final SearchQueryRepository searchQueryRepository;

    @Autowired(required = false)
    private RateLimiterService rateLimiterService;

    @Autowired(required = false)
    private ClientIpResolver clientIpResolver;

    @PostMapping
    @Operation(
        summary = "Tìm kiếm sản phẩm",
        description = "Nhận câu truy vấn ngôn ngữ tự nhiên, trích xuất ràng buộc bằng LLM, xếp hạng và trả về top-K sản phẩm phù hợp nhất."
    )
    public ResponseEntity<SearchResponse> search(
            @Valid @RequestBody SearchRequest request,
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest httpRequest
    ) {
        if (rateLimiterService != null) {
            String clientIp = clientIpResolver != null
                    ? clientIpResolver.resolveClientIp(httpRequest)
                    : (httpRequest != null && httpRequest.getRemoteAddr() != null ? httpRequest.getRemoteAddr() : "127.0.0.1");
            String key = "search:ip:" + clientIp;
            if (!rateLimiterService.tryConsume(key, SEARCH_MAX_PER_MIN, SEARCH_WINDOW_MS)) {
                long wait = rateLimiterService.getRemainingSeconds(key, SEARCH_WINDOW_MS);
                throw new TooManyRequestsException("Bạn đang tìm kiếm quá nhanh. Vui lòng thử lại sau " + wait + " giây.");
            }
        }

        // Chỉ gắn userId khi đã xác thực JWT hợp lệ — tuyệt đối không tin userId/userEmail từ client body
        Long resolvedUserId = (principal != null && principal.getId() != null)
                ? principal.getId().longValue()
                : null;

        SearchResponse response = searchService.search(request, resolvedUserId);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/history")
    @Operation(
        summary = "Lấy lịch sử tìm kiếm của tài khoản đang đăng nhập",
        description = "Chỉ trả về lịch sử tìm kiếm thuộc quyền sở hữu của người dùng đã xác thực JWT."
    )
    public ResponseEntity<List<Map<String, Object>>> getSearchHistory(
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        if (principal == null || principal.getId() == null) {
            return ResponseEntity.status(401).build();
        }

        List<SearchQuery> list = searchQueryRepository.findTop20ByUserIdOrderByCreatedAtDesc(principal.getId());

        List<Map<String, Object>> result = new ArrayList<>();
        for (SearchQuery sq : list) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", sq.getId().toString());
            map.put("queryText", sq.getQueryText());
            map.put("categoryCode", sq.getCategoryDetected() != null ? sq.getCategoryDetected().getCode() : null);
            map.put("timestamp", sq.getCreatedAt() != null ? sq.getCreatedAt().toString() : null);
            if (sq.getExtractedCriteria() != null) {
                map.put("target", sq.getExtractedCriteria().get("target"));
                map.put("budgetMax", sq.getExtractedCriteria().get("budgetMax"));
            }
            result.add(map);
        }
        return ResponseEntity.ok(result);
    }

    @DeleteMapping("/history")
    @Transactional
    @Operation(
        summary = "Xóa lịch sử tìm kiếm của tài khoản đang đăng nhập",
        description = "Gỡ liên kết lịch sử tìm kiếm cá nhân của người dùng hiện tại mà vẫn bảo toàn dữ liệu benchmark/audit."
    )
    public ResponseEntity<Void> clearSearchHistory(
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        if (principal == null || principal.getId() == null) {
            return ResponseEntity.status(401).build();
        }
        searchQueryRepository.detachUserHistory(principal.getId());
        return ResponseEntity.noContent().build();
    }
}
