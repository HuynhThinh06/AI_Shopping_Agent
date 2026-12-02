package com.shoppingagent.auth;

import com.shoppingagent.auth.dto.*;
import com.shoppingagent.shared.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
@Tag(name = "Authentication & Authorization", description = "Đăng nhập, đăng ký qua Gmail OTP và xác thực JWT với Refresh Token Rotation (RTR)")
public class AuthController {

    private static final String REFRESH_COOKIE_NAME = "refreshToken";
    private static final String REFRESH_COOKIE_PATH = "/api/auth";

    private final AuthService authService;

    @Value("${security.cookie.secure:false}")
    private boolean cookieSecure;

    @Value("${security.cookie.same-site:Lax}")
    private String cookieSameSite;

    @PostMapping("/login")
    @Operation(summary = "Đăng nhập hệ thống (bằng username hoặc email + password)")
    public ResponseEntity<AuthResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse
    ) {
        AuthResponse res = authService.login(request, httpRequest);
        setRefreshTokenCookie(httpResponse, res.getRefreshToken());
        return ResponseEntity.ok(res);
    }

    @PostMapping("/register-initiate")
    @Operation(summary = "Bước 1: Tiếp nhận thông tin đăng ký, sinh OTP và gửi qua Gmail")
    public ResponseEntity<RegisterInitiateResponse> initiateRegistration(
            @Valid @RequestBody RegisterRequest request,
            HttpServletRequest httpRequest
    ) {
        RegisterInitiateResponse res = authService.initiateRegistration(request, httpRequest);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/register-verify")
    @Operation(summary = "Bước 2: Xác nhận OTP từ Gmail, tạo tài khoản chính thức và cấp JWT token")
    public ResponseEntity<AuthResponse> verifyRegistrationOtp(
            @Valid @RequestBody VerifyOtpRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse
    ) {
        AuthResponse res = authService.verifyRegistrationOtp(request, httpRequest);
        setRefreshTokenCookie(httpResponse, res.getRefreshToken());
        return ResponseEntity.ok(res);
    }

    @PostMapping("/resend-otp")
    @Operation(summary = "Gửi lại mã OTP qua Gmail khi mã cũ hết hạn hoặc thất lạc")
    public ResponseEntity<RegisterInitiateResponse> resendOtp(
            @Valid @RequestBody ResendOtpRequest request,
            HttpServletRequest httpRequest
    ) {
        RegisterInitiateResponse res = authService.resendRegistrationOtp(request, httpRequest);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/refresh")
    @Operation(summary = "Làm mới Access Token thông qua Refresh Token Rotation (RTR) trong HttpOnly Cookie")
    public ResponseEntity<AuthResponse> refreshToken(
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse
    ) {
        String rawToken = extractRefreshTokenFromCookie(httpRequest);
        AuthResponse res = authService.refreshToken(rawToken, httpRequest);
        setRefreshTokenCookie(httpResponse, res.getRefreshToken());
        return ResponseEntity.ok(res);
    }

    @PostMapping("/logout")
    @Operation(summary = "Đăng xuất khỏi hệ thống và vô hiệu hóa phiên làm việc")
    public ResponseEntity<Map<String, String>> logout(
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse
    ) {
        String rawToken = extractRefreshTokenFromCookie(httpRequest);
        Integer userId = principal != null ? principal.getId() : null;
        Long sessionId = principal != null ? principal.getSessionId() : null;
        authService.logout(rawToken, userId, sessionId);
        clearRefreshTokenCookie(httpResponse);
        return ResponseEntity.ok(Map.of("message", "Đăng xuất thành công"));
    }

    @PostMapping("/change-password")
    @Operation(summary = "Đổi mật khẩu cho tài khoản đang đăng nhập và thu hồi các phiên khác")
    public ResponseEntity<Map<String, Object>> changePassword(
            @Valid @RequestBody ChangePasswordRequest request,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        if (principal == null || principal.getId() == null) {
            return ResponseEntity.status(401).build();
        }
        authService.changePassword(principal.getId(), principal.getSessionId(), request);
        return ResponseEntity.ok(Map.of("success", true, "message", "Đổi mật khẩu thành công. Các thiết bị khác đã được đăng xuất."));
    }

    @PostMapping("/forgot-password")
    @Operation(summary = "Yêu cầu mã OTP khôi phục mật khẩu qua email")
    public ResponseEntity<RegisterInitiateResponse> forgotPassword(
            @Valid @RequestBody ForgotPasswordRequest request,
            HttpServletRequest httpRequest
    ) {
        return ResponseEntity.ok(authService.initiateForgotPassword(request, httpRequest));
    }

    @PostMapping("/reset-password")
    @Operation(summary = "Xác thực OTP và đặt lại mật khẩu mới")
    public ResponseEntity<Map<String, Object>> resetPassword(
            @Valid @RequestBody ResetPasswordRequest request
    ) {
        authService.resetPassword(request);
        return ResponseEntity.ok(Map.of("success", true, "message", "Đặt lại mật khẩu thành công. Vui lòng đăng nhập lại."));
    }

    @GetMapping("/me")
    @Operation(summary = "Lấy thông tin tài khoản đang đăng nhập")
    public ResponseEntity<AuthResponse.UserSummary> getCurrentUser(@AuthenticationPrincipal UserPrincipal principal) {
        if (principal == null) {
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.ok(authService.getMe(principal.getUsername()));
    }

    @PutMapping("/me")
    @Operation(summary = "Cập nhật tên hiển thị cho tài khoản đang đăng nhập")
    public ResponseEntity<AuthResponse.UserSummary> updateProfile(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody UpdateProfileRequest request
    ) {
        if (principal == null) {
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.ok(authService.updateProfile(principal.getId(), request.getDisplayName()));
    }

    @GetMapping("/sessions")
    @Operation(summary = "Xem danh sách các thiết bị & phiên đăng nhập đang hoạt động")
    public ResponseEntity<List<UserSessionDTO>> getSessions(
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest httpRequest
    ) {
        if (principal == null) {
            return ResponseEntity.status(401).build();
        }
        String currentToken = extractRefreshTokenFromCookie(httpRequest);
        return ResponseEntity.ok(authService.getActiveSessions(principal.getId(), currentToken, principal.getSessionId()));
    }

    @DeleteMapping("/sessions/{sessionId}")
    @Operation(summary = "Thu hồi từ xa một phiên đăng nhập cụ thể")
    public ResponseEntity<Map<String, Object>> revokeSession(
            @PathVariable Long sessionId,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        if (principal == null) {
            return ResponseEntity.status(401).build();
        }
        authService.revokeSession(principal.getId(), sessionId);
        return ResponseEntity.ok(Map.of("success", true, "message", "Đã thu hồi phiên đăng nhập #" + sessionId));
    }

    @DeleteMapping("/sessions/other")
    @Operation(summary = "Đăng xuất khỏi tất cả các thiết bị khác")
    public ResponseEntity<Map<String, Object>> revokeOtherSessions(
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest httpRequest
    ) {
        if (principal == null) {
            return ResponseEntity.status(401).build();
        }
        String currentToken = extractRefreshTokenFromCookie(httpRequest);
        authService.revokeAllOtherSessions(principal.getId(), currentToken, principal.getSessionId());
        return ResponseEntity.ok(Map.of("success", true, "message", "Đã đăng xuất khỏi tất cả các thiết bị khác thành công"));
    }

    private void setRefreshTokenCookie(HttpServletResponse response, String refreshToken) {
        if (refreshToken == null) return;
        ResponseCookie cookie = ResponseCookie.from(REFRESH_COOKIE_NAME, refreshToken)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path(REFRESH_COOKIE_PATH)
                .maxAge(Duration.ofDays(7))
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void clearRefreshTokenCookie(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(REFRESH_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path(REFRESH_COOKIE_PATH)
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private String extractRefreshTokenFromCookie(HttpServletRequest request) {
        if (request != null && request.getCookies() != null) {
            for (Cookie c : request.getCookies()) {
                if (REFRESH_COOKIE_NAME.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                    return c.getValue().trim();
                }
            }
        }
        return null;
    }
}
