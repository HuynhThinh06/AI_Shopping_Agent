package com.shoppingagent.auth;

import com.shoppingagent.admin.UserRepository;
import com.shoppingagent.auth.dto.*;
import com.shoppingagent.shared.entity.EmailVerification;
import com.shoppingagent.shared.entity.User;
import com.shoppingagent.shared.entity.UserSession;
import com.shoppingagent.shared.security.JwtTokenProvider;
import com.shoppingagent.shared.security.RateLimiterService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("AuthService — Kiểm thử xác thực, JWT pair, RTR và Quản lý phiên (Session Management)")
class AuthServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserSessionRepository userSessionRepository;

    @Mock
    private EmailVerificationRepository emailVerificationRepository;

    @Mock
    private EmailService emailService;

    @Mock
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtTokenProvider jwtTokenProvider;

    @Mock
    private RateLimiterService rateLimiterService;

    @InjectMocks
    private AuthService authService;

    @BeforeEach
    void setUpMocks() {
        lenient().when(rateLimiterService.tryConsume(anyString(), anyInt(), anyLong())).thenReturn(true);
    }

    @Test
    @DisplayName("Đăng nhập thành công với username và password chính xác")
    void shouldLoginSuccessfullyWithUsername() {
        User user = User.builder()
                .id(1)
                .username("admin")
                .email("admin@shoppingagent.com")
                .passwordHash("$2a$10$hashedPassword")
                .role("admin")
                .displayName("Admin User")
                .isActive(true)
                .build();

        when(userRepository.findByUsername("admin")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password123", "$2a$10$hashedPassword")).thenReturn(true);
        when(jwtTokenProvider.generateToken(user)).thenReturn("mock-jwt-token");
        when(jwtTokenProvider.generateRefreshToken()).thenReturn("mock-refresh-token");
        when(jwtTokenProvider.hashToken("mock-refresh-token")).thenReturn("mock-token-hash");
        when(jwtTokenProvider.getJwtExpirationMs()).thenReturn(900000L);

        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("admin")
                .password("password123")
                .build();

        AuthResponse response = authService.login(request, null);

        assertThat(response).isNotNull();
        assertThat(response.getToken()).isEqualTo("mock-jwt-token");
        assertThat(response.getAccessToken()).isEqualTo("mock-jwt-token");
        assertThat(response.getRefreshToken()).isEqualTo("mock-refresh-token");
        assertThat(response.getUser().getUsername()).isEqualTo("admin");
        assertThat(response.getUser().getRole()).isEqualTo("admin");
        verify(userSessionRepository, times(1)).save(any(UserSession.class));
    }

    @Test
    @DisplayName("Đăng nhập thất bại khi sai mật khẩu")
    void shouldFailLoginWhenPasswordIncorrect() {
        User user = User.builder()
                .id(2)
                .username("tuananh")
                .email("tuananh@gmail.com")
                .passwordHash("$2a$10$hashedPassword")
                .role("user")
                .isActive(true)
                .build();

        when(userRepository.findByUsername("tuananh")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrongpass", "$2a$10$hashedPassword")).thenReturn(false);

        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("tuananh")
                .password("wrongpass")
                .build();

        assertThatThrownBy(() -> authService.login(request, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Tài khoản hoặc mật khẩu không chính xác");
    }

    @Test
    @DisplayName("Đăng nhập thất bại khi tài khoản bị khóa (isActive = false)")
    void shouldFailLoginWhenAccountIsLocked() {
        User user = User.builder()
                .id(3)
                .username("spambot")
                .email("spam@bot.com")
                .passwordHash("$2a$10$hashedPassword")
                .role("user")
                .isActive(false)
                .build();

        when(userRepository.findByUsername("spambot")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password123", "$2a$10$hashedPassword")).thenReturn(true);

        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("spambot")
                .password("password123")
                .build();

        assertThatThrownBy(() -> authService.login(request, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Tài khoản của bạn đã bị khóa");
    }

    @Test
    @DisplayName("Bảo mật: resendRegistrationOtp chặn spam bằng lastSentAt ngay cả khi createdAt đã quá 60s")
    void shouldRejectResendOtpWithinCooldownBasedOnLastSentAt() {
        ResendOtpRequest request = ResendOtpRequest.builder()
                .email("otp_user@example.com")
                .build();

        EmailVerification verification = EmailVerification.builder()
                .id(1L)
                .email("otp_user@example.com")
                .otpHash("old-hmac-hash")
                .type("REGISTRATION")
                .createdAt(LocalDateTime.now().minusMinutes(3))
                .lastSentAt(LocalDateTime.now().minusSeconds(15))
                .resendCount(1)
                .attempts(0)
                .isUsed(false)
                .build();

        when(emailVerificationRepository.findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc("otp_user@example.com", "REGISTRATION"))
                .thenReturn(Optional.of(verification));

        assertThatThrownBy(() -> authService.resendRegistrationOtp(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("60 giây");
        verify(emailService, never()).sendOtpEmail(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Bảo mật: resendRegistrationOtp chặn khi vượt quá tối đa 3 lần gửi lại")
    void shouldRejectResendOtpWhenExceedingMaxResendCount() {
        ResendOtpRequest request = ResendOtpRequest.builder()
                .email("otp_user@example.com")
                .build();

        EmailVerification verification = EmailVerification.builder()
                .id(1L)
                .email("otp_user@example.com")
                .otpHash("old-hmac-hash")
                .type("REGISTRATION")
                .createdAt(LocalDateTime.now().minusMinutes(4))
                .lastSentAt(LocalDateTime.now().minusSeconds(90))
                .resendCount(3)
                .attempts(0)
                .isUsed(false)
                .build();

        when(emailVerificationRepository.findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc("otp_user@example.com", "REGISTRATION"))
                .thenReturn(Optional.of(verification));

        assertThatThrownBy(() -> authService.resendRegistrationOtp(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("vượt quá số lần gửi lại");
    }

    @Test
    @DisplayName("Bảo mật: Đổi mật khẩu thành công và thu hồi toàn bộ các phiên đăng nhập khác")
    void shouldChangePasswordAndRevokeOtherSessions() {
        User user = User.builder()
                .id(12)
                .username("member")
                .passwordHash("$2a$10$currentHash")
                .isActive(true)
                .build();

        when(userRepository.findById(12)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("OldPass123", "$2a$10$currentHash")).thenReturn(true);
        when(passwordEncoder.matches("NewPass123", "$2a$10$currentHash")).thenReturn(false);
        when(passwordEncoder.encode("NewPass123")).thenReturn("$2a$10$newHash");

        authService.changePassword(12, 55L, new ChangePasswordRequest("OldPass123", "NewPass123"));

        assertThat(user.getPasswordHash()).isEqualTo("$2a$10$newHash");
        verify(userRepository).save(user);
        verify(userSessionRepository).revokeAllOtherSessions(12, 55L);
    }

    @Test
    @DisplayName("Bảo mật: Đặt lại mật khẩu qua OTP hợp lệ và thu hồi toàn bộ phiên cũ")
    void shouldResetPasswordAndRevokeAllSessions() {
        EmailVerification verification = EmailVerification.builder()
                .id(9L)
                .email("user@example.com")
                .otpHash("otp-hash")
                .type("FORGOT_PASSWORD")
                .expiresAt(LocalDateTime.now().plusMinutes(4))
                .attempts(0)
                .isUsed(false)
                .build();

        User user = User.builder()
                .id(20)
                .email("user@example.com")
                .passwordHash("$2a$10$oldHash")
                .isActive(true)
                .build();

        when(emailVerificationRepository.findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc("user@example.com", "FORGOT_PASSWORD"))
                .thenReturn(Optional.of(verification));
        when(jwtTokenProvider.verifyOtp("654321", "otp-hash")).thenReturn(true);
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(passwordEncoder.encode("NewStrongPass1")).thenReturn("$2a$10$resetHash");

        authService.resetPassword(new ResetPasswordRequest("user@example.com", "654321", "NewStrongPass1"));

        assertThat(verification.getIsUsed()).isTrue();
        assertThat(user.getPasswordHash()).isEqualTo("$2a$10$resetHash");
        verify(userSessionRepository).revokeAllByUserId(20);
    }

    @Test
    @DisplayName("Refresh Token thành công với Refresh Token Rotation (RTR)")
    void shouldRefreshTokenSuccessfully() {
        User user = User.builder()
                .id(1)
                .username("tuananh")
                .role("user")
                .isActive(true)
                .build();

        UserSession activeSession = UserSession.builder()
                .id(100L)
                .user(user)
                .tokenHash("hashed-refresh-token")
                .isRevoked(false)
                .expiresAt(LocalDateTime.now().plusDays(5))
                .build();

        when(jwtTokenProvider.hashToken("valid-raw-refresh-token")).thenReturn("hashed-refresh-token");
        when(userSessionRepository.findByTokenHashForUpdate("hashed-refresh-token")).thenReturn(Optional.of(activeSession));

        when(jwtTokenProvider.generateToken(user)).thenReturn("new-access-token");
        when(jwtTokenProvider.generateRefreshToken()).thenReturn("new-raw-refresh-token");
        when(jwtTokenProvider.hashToken("new-raw-refresh-token")).thenReturn("new-hashed-token");
        when(jwtTokenProvider.getJwtExpirationMs()).thenReturn(900000L);

        AuthResponse response = authService.refreshToken("valid-raw-refresh-token", null);

        assertThat(response).isNotNull();
        assertThat(response.getAccessToken()).isEqualTo("new-access-token");
        assertThat(response.getRefreshToken()).isEqualTo("new-raw-refresh-token");
        assertThat(activeSession.getIsRevoked()).isTrue(); // Token cũ đã bị xoay vòng (revoke)
        verify(userSessionRepository, times(2)).save(any(UserSession.class)); // 1 lần revoke session cũ, 1 lần tạo session mới
    }

    @Test
    @DisplayName("Theft Detection: Phát hiện token đã bị thu hồi được sử dụng lại -> Hủy toàn bộ phiên làm việc của user")
    void shouldDetectTheftAndRevokeAllSessionsWhenRevokedTokenReused() {
        User user = User.builder()
                .id(1)
                .username("compromised_user")
                .build();

        UserSession revokedSession = UserSession.builder()
                .id(101L)
                .user(user)
                .tokenHash("stolen-token-hash")
                .isRevoked(true) // Đã bị revoke trước đó
                .expiresAt(LocalDateTime.now().plusDays(3))
                .build();

        when(jwtTokenProvider.hashToken("stolen-token")).thenReturn("stolen-token-hash");
        when(userSessionRepository.findByTokenHashForUpdate("stolen-token-hash")).thenReturn(Optional.of(revokedSession));

        assertThatThrownBy(() -> authService.refreshToken("stolen-token", null))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Cảnh báo an toàn");

        verify(userSessionRepository, times(1)).revokeAllByUserId(1);
    }

    @Test
    @DisplayName("Theft Detection Config: refreshToken() phải cấu hình noRollbackFor = SecurityException.class để không bị rollback lệnh thu hồi phiên")
    void shouldConfigureNoRollbackForSecurityExceptionOnRefreshToken() throws NoSuchMethodException {
        var method = AuthService.class.getDeclaredMethod("refreshToken", String.class, jakarta.servlet.http.HttpServletRequest.class);
        var transactional = method.getAnnotation(org.springframework.transaction.annotation.Transactional.class);

        assertThat(transactional).isNotNull();
        assertThat(transactional.noRollbackFor()).contains(SecurityException.class);
    }

    @Test
    @DisplayName("Expired Refresh Token: Đánh dấu isRevoked = true và lưu DB trước khi ném SecurityException")
    void shouldRevokeExpiredSessionBeforeThrowingSecurityException() {
        User user = User.builder()
                .id(1)
                .username("expired_user")
                .build();

        UserSession expiredSession = UserSession.builder()
                .id(102L)
                .user(user)
                .tokenHash("expired-token-hash")
                .isRevoked(false)
                .expiresAt(LocalDateTime.now().minusMinutes(5))
                .build();

        when(jwtTokenProvider.hashToken("expired-token")).thenReturn("expired-token-hash");
        when(userSessionRepository.findByTokenHashForUpdate("expired-token-hash")).thenReturn(Optional.of(expiredSession));

        assertThatThrownBy(() -> authService.refreshToken("expired-token", null))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Phiên đăng nhập đã hết hạn");

        assertThat(expiredSession.getIsRevoked()).isTrue();
        verify(userSessionRepository, times(1)).save(expiredSession);
    }

    @Test
    @DisplayName("Thu hồi phiên đăng nhập của chính mình thành công")
    void shouldRevokeOwnSessionSuccessfully() {
        User user = User.builder().id(7).build();
        UserSession session = UserSession.builder().id(999L).user(user).isRevoked(false).build();

        when(userSessionRepository.findById(999L)).thenReturn(Optional.of(session));

        authService.revokeSession(7, 999L);

        assertThat(session.getIsRevoked()).isTrue();
        verify(userSessionRepository, times(1)).save(session);
    }

    @Test
    @DisplayName("OTP HMAC-SHA-256: Khởi tạo đăng ký (initiateRegistration) băm OTP bằng HMAC và gửi mail")
    void shouldInitiateRegistrationWithHmacSha256Otp() throws Exception {
        RegisterRequest request = RegisterRequest.builder()
                .username("otp_user")
                .email("otp_user@example.com")
                .password("Password123!")
                .displayName("OTP Member")
                .build();

        when(userRepository.findByUsername("otp_user")).thenReturn(Optional.empty());
        when(userRepository.findByEmail("otp_user@example.com")).thenReturn(Optional.empty());
        when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$encodedHash");
        when(objectMapper.writeValueAsString(any())).thenReturn("{\"username\":\"otp_user\"}");
        when(jwtTokenProvider.hashOtp(anyString())).thenReturn("mock-hmac-sha256-otp-hash-64chars-long-1234567890abcdefabcdef123456");

        RegisterInitiateResponse response = authService.initiateRegistration(request);

        assertThat(response).isNotNull();
        assertThat(response.getEmail()).isEqualTo("otp_user@example.com");
        assertThat(response.getExpiresInSeconds()).isEqualTo(300);

        verify(jwtTokenProvider, times(1)).hashOtp(anyString());
        verify(emailVerificationRepository, times(1)).save(any(EmailVerification.class));
        verify(emailService, times(1)).sendOtpEmail(eq("otp_user@example.com"), anyString(), anyString());
    }

    @Test
    @DisplayName("OTP HMAC-SHA-256: Xác thực OTP thành công với Constant-Time verifyOtp")
    void shouldVerifyRegistrationOtpSuccessfullyWhenHmacMatches() throws Exception {
        VerifyOtpRequest request = VerifyOtpRequest.builder()
                .email("otp_user@example.com")
                .otp("123456")
                .build();

        EmailVerification verification = EmailVerification.builder()
                .id(1L)
                .email("otp_user@example.com")
                .otpHash("stored-hmac-hash")
                .type("REGISTRATION")
                .registrationPayload("{\"username\":\"otp_user\",\"email\":\"otp_user@example.com\",\"passwordHash\":\"$2a$10$hash\",\"displayName\":\"OTP Member\"}")
                .expiresAt(LocalDateTime.now().plusMinutes(4))
                .attempts(0)
                .isUsed(false)
                .build();

        when(emailVerificationRepository.findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc("otp_user@example.com", "REGISTRATION"))
                .thenReturn(Optional.of(verification));
        when(jwtTokenProvider.verifyOtp("123456", "stored-hmac-hash")).thenReturn(true);
        when(objectMapper.readValue(anyString(), eq(AuthService.PendingUserPayload.class)))
                .thenReturn(new AuthService.PendingUserPayload("otp_user", "otp_user@example.com", "$2a$10$hash", "OTP Member"));

        User savedUser = User.builder()
                .id(50)
                .username("otp_user")
                .email("otp_user@example.com")
                .role("user")
                .isActive(true)
                .build();

        when(userRepository.findByUsername("otp_user")).thenReturn(Optional.empty());
        when(userRepository.findByEmail("otp_user@example.com")).thenReturn(Optional.empty());
        when(userRepository.save(any(User.class))).thenReturn(savedUser);

        when(jwtTokenProvider.generateToken(savedUser)).thenReturn("new-user-access-token");
        when(jwtTokenProvider.generateRefreshToken()).thenReturn("new-user-refresh-token");
        when(jwtTokenProvider.hashToken("new-user-refresh-token")).thenReturn("refresh-token-hash");
        when(jwtTokenProvider.getJwtExpirationMs()).thenReturn(900000L);

        AuthResponse authResponse = authService.verifyRegistrationOtp(request, null);

        assertThat(authResponse).isNotNull();
        assertThat(authResponse.getAccessToken()).isEqualTo("new-user-access-token");
        assertThat(verification.getIsUsed()).isTrue();
        verify(emailVerificationRepository, times(1)).save(verification);
        verify(userRepository, times(1)).save(any(User.class));
    }

    @Test
    @DisplayName("OTP HMAC-SHA-256: Xác thực OTP thất bại khi mã không khớp -> tăng số lần thử")
    void shouldFailVerifyRegistrationOtpWhenHmacMismatch() {
        VerifyOtpRequest request = VerifyOtpRequest.builder()
                .email("otp_user@example.com")
                .otp("999999")
                .build();

        EmailVerification verification = EmailVerification.builder()
                .id(1L)
                .email("otp_user@example.com")
                .otpHash("stored-hmac-hash")
                .type("REGISTRATION")
                .registrationPayload("{}")
                .expiresAt(LocalDateTime.now().plusMinutes(4))
                .attempts(2)
                .isUsed(false)
                .build();

        when(emailVerificationRepository.findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc("otp_user@example.com", "REGISTRATION"))
                .thenReturn(Optional.of(verification));
        when(jwtTokenProvider.verifyOtp("999999", "stored-hmac-hash")).thenReturn(false);

        assertThatThrownBy(() -> authService.verifyRegistrationOtp(request, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Mã xác thực không chính xác. Bạn còn 2 lần thử.");

        assertThat(verification.getAttempts()).isEqualTo(3);
        verify(emailVerificationRepository, times(1)).save(verification);
    }

    @Test
    @DisplayName("OTP HMAC-SHA-256: Gửi lại mã OTP (resendRegistrationOtp) sinh và băm mã mới bằng HMAC")
    void shouldResendRegistrationOtpWithNewHmac() {
        ResendOtpRequest request = ResendOtpRequest.builder()
                .email("otp_user@example.com")
                .build();

        EmailVerification verification = EmailVerification.builder()
                .id(1L)
                .email("otp_user@example.com")
                .otpHash("old-hmac-hash")
                .type("REGISTRATION")
                .createdAt(LocalDateTime.now().minusSeconds(70)) // Qua cooldown 60s
                .attempts(3)
                .isUsed(false)
                .build();

        when(emailVerificationRepository.findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc("otp_user@example.com", "REGISTRATION"))
                .thenReturn(Optional.of(verification));
        when(jwtTokenProvider.hashOtp(anyString())).thenReturn("brand-new-hmac-sha256-hash");

        RegisterInitiateResponse response = authService.resendRegistrationOtp(request);

        assertThat(response).isNotNull();
        assertThat(verification.getOtpHash()).isEqualTo("brand-new-hmac-sha256-hash");
        assertThat(verification.getAttempts()).isEqualTo(0);
        verify(jwtTokenProvider, times(1)).hashOtp(anyString());
        verify(emailVerificationRepository, times(1)).save(verification);
        verify(emailService, times(1)).sendOtpEmail(eq("otp_user@example.com"), anyString(), anyString());
    }

    @Test
    @DisplayName("RTR Grace Window (10s): Request refresh đồng thời với token vừa rotate trả lại response cũ, không revoke phiên")
    void shouldServeRecentlyRotatedTokenWithinGraceWindow() {
        User user = User.builder()
                .id(7)
                .username("concurrent_user")
                .email("concurrent@example.com")
                .role("user")
                .isActive(true)
                .build();

        UserSession activeSession = UserSession.builder()
                .id(77L)
                .user(user)
                .tokenHash("hash-raw-1")
                .isRevoked(false)
                .expiresAt(LocalDateTime.now().plusDays(7))
                .build();

        when(jwtTokenProvider.hashToken("raw-refresh-1")).thenReturn("hash-raw-1");
        when(userSessionRepository.findByTokenHashForUpdate("hash-raw-1")).thenReturn(Optional.of(activeSession));
        when(jwtTokenProvider.generateToken(user)).thenReturn("rotated-jwt-token");
        when(jwtTokenProvider.generateRefreshToken()).thenReturn("rotated-refresh-2");
        when(jwtTokenProvider.hashToken("rotated-refresh-2")).thenReturn("hash-rotated-2");
        when(jwtTokenProvider.getJwtExpirationMs()).thenReturn(900000L);

        AuthResponse first = authService.refreshToken("raw-refresh-1", null);
        // Lần gọi thứ 2 gần như đồng thời (trong 10s grace window) vẫn dùng raw-refresh-1
        AuthResponse concurrentSecond = authService.refreshToken("raw-refresh-1", null);

        assertThat(first.getAccessToken()).isEqualTo("rotated-jwt-token");
        assertThat(concurrentSecond).isSameAs(first);
        verify(userSessionRepository, never()).revokeAllByUserId(any());
        // Session cũ chỉ query findByTokenHashForUpdate đúng 1 lần (lần 2 hit grace window cache)
        verify(userSessionRepository, times(1)).findByTokenHashForUpdate("hash-raw-1");
    }

    @Test
    @DisplayName("RefreshToken rỗng hoặc null ném SecurityException (401)")
    void shouldThrowSecurityExceptionWhenRefreshTokenIsBlank() {
        assertThatThrownBy(() -> authService.refreshToken("   ", null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> authService.refreshToken(null, null))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    @DisplayName("Đăng nhập bằng email truy vấn trực tiếp findByEmail (chỉ 1 query DB)")
    void shouldLookupByEmailDirectlyWhenIdentifierContainsAtSign() {
        User user = User.builder()
                .id(9)
                .username("user_email")
                .email("user@example.com")
                .passwordHash("$2a$10$hashedPassword")
                .role("user")
                .displayName("Email User")
                .isActive(true)
                .build();

        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("secret123", "$2a$10$hashedPassword")).thenReturn(true);
        when(jwtTokenProvider.generateToken(user)).thenReturn("jwt-email");
        when(jwtTokenProvider.generateRefreshToken()).thenReturn("ref-email");
        when(jwtTokenProvider.hashToken("ref-email")).thenReturn("hash-email");
        when(jwtTokenProvider.getJwtExpirationMs()).thenReturn(900000L);

        AuthResponse response = authService.login(
                LoginRequest.builder().usernameOrEmail("user@example.com").password("secret123").build(),
                null);

        assertThat(response.getAccessToken()).isEqualTo("jwt-email");
        verify(userRepository, times(1)).findByEmail("user@example.com");
        verify(userRepository, never()).findByUsername(anyString());
    }

    @Test
    @DisplayName("Forgot Password: Chặn gửi lại OTP trong vòng 60 giây (TooManyRequestsException) và phân tách IP qua HttpServletRequest")
    void shouldEnforceCooldownAndUseRequestIpOnForgotPassword() {
        jakarta.servlet.http.HttpServletRequest req = mock(jakarta.servlet.http.HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn("203.0.113.10");
        when(rateLimiterService.tryConsume(eq("forgot_pwd:ip:203.0.113.10"), anyInt(), anyLong())).thenReturn(true);
        when(rateLimiterService.tryConsume(eq("forgot_pwd_cd:member@example.com"), eq(1), eq(60_000L))).thenReturn(true, false);
        when(rateLimiterService.getRemainingSeconds("forgot_pwd_cd:member@example.com", 60_000L)).thenReturn(45L);
        when(userRepository.findByEmail("member@example.com")).thenReturn(Optional.empty());

        ForgotPasswordRequest forgotReq = ForgotPasswordRequest.builder().email("member@example.com").build();
        RegisterInitiateResponse first = authService.initiateForgotPassword(forgotReq, req);
        assertThat(first.getEmail()).isEqualTo("member@example.com");

        assertThatThrownBy(() -> authService.initiateForgotPassword(forgotReq, req))
                .isInstanceOf(com.shoppingagent.shared.exception.TooManyRequestsException.class)
                .hasMessageContaining("45");
        verify(rateLimiterService, times(2)).tryConsume(eq("forgot_pwd:ip:203.0.113.10"), anyInt(), anyLong());
    }

    @Test
    @DisplayName("Cập nhật hồ sơ (updateProfile): lưu displayName hợp lệ và từ chối tên quá ngắn")
    void shouldUpdateDisplayNameSuccessfullyAndRejectShortName() {
        User user = User.builder()
                .id(15)
                .username("profile_user")
                .email("profile@example.com")
                .displayName("Old Name")
                .role("user")
                .isActive(true)
                .build();

        when(userRepository.findById(15)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthResponse.UserSummary updated = authService.updateProfile(15, "  New Display Name  ");
        assertThat(updated.getDisplayName()).isEqualTo("New Display Name");
        verify(userRepository, times(1)).save(user);

        assertThatThrownBy(() -> authService.updateProfile(15, "A"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2 ký tự");
    }

    @Test
    @DisplayName("LOW #19: 2 luồng đồng thời refresh cùng 1 refreshToken đều thành công nhờ grace window + lock, không kích hoạt revokeAllByUserId")
    void shouldSerializeConcurrentRefreshRequestsWithoutFalseTheftRevocation() throws Exception {
        User user = User.builder()
                .id(77)
                .username("concurrent_user")
                .email("concurrent@example.com")
                .role("user")
                .isActive(true)
                .build();

        UserSession activeSession = UserSession.builder()
                .id(777L)
                .user(user)
                .tokenHash("concurrent-token-hash")
                .isRevoked(false)
                .expiresAt(LocalDateTime.now().plusDays(5))
                .build();

        when(jwtTokenProvider.hashToken("concurrent-raw-token")).thenReturn("concurrent-token-hash");
        when(userSessionRepository.findByTokenHashForUpdate("concurrent-token-hash"))
                .thenReturn(Optional.of(activeSession));
        when(jwtTokenProvider.generateToken(user)).thenReturn("concurrent-new-access");
        when(jwtTokenProvider.generateRefreshToken()).thenReturn("concurrent-new-refresh");
        when(jwtTokenProvider.hashToken("concurrent-new-refresh")).thenReturn("concurrent-new-refresh-hash");
        when(jwtTokenProvider.getJwtExpirationMs()).thenReturn(900000L);

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch readyLatch = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Callable<AuthResponse> task = () -> {
                readyLatch.countDown();
                startLatch.await();
                return authService.refreshToken("concurrent-raw-token", null);
            };
            java.util.concurrent.Future<AuthResponse> f1 = pool.submit(task);
            java.util.concurrent.Future<AuthResponse> f2 = pool.submit(task);
            readyLatch.await();
            startLatch.countDown();

            AuthResponse r1 = f1.get(5, java.util.concurrent.TimeUnit.SECONDS);
            AuthResponse r2 = f2.get(5, java.util.concurrent.TimeUnit.SECONDS);

            assertThat(r1.getAccessToken()).isEqualTo("concurrent-new-access");
            assertThat(r2.getAccessToken()).isEqualTo("concurrent-new-access");
            verify(userSessionRepository, never()).revokeAllByUserId(anyInt());
            verify(userSessionRepository, times(1)).findByTokenHashForUpdate("concurrent-token-hash");
        } finally {
            pool.shutdownNow();
        }
    }
}
