package com.shoppingagent.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppingagent.admin.UserRepository;
import com.shoppingagent.auth.dto.*;
import com.shoppingagent.shared.entity.EmailVerification;
import com.shoppingagent.shared.entity.User;
import com.shoppingagent.shared.entity.UserSession;
import com.shoppingagent.shared.exception.TooManyRequestsException;
import com.shoppingagent.shared.security.ClientIpResolver;
import com.shoppingagent.shared.security.JwtTokenProvider;
import com.shoppingagent.shared.security.RateLimiterService;
import com.shoppingagent.shared.security.SessionAuthCacheService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final long LOGIN_WINDOW_MS = 60_000L;
    private static final int LOGIN_IP_MAX_ATTEMPTS = 10;
    private static final int LOGIN_ACCOUNT_MAX_ATTEMPTS = 5;

    private static final long OTP_WINDOW_MS = 600_000L; // 10 phút
    private static final int OTP_IP_MAX_ATTEMPTS = 5;
    private static final int OTP_EMAIL_MAX_ATTEMPTS = 3;
    private static final int MAX_RESEND_COUNT = 3;
    private static final int RESEND_COOLDOWN_SECONDS = 60;
    private static final long ROTATION_GRACE_WINDOW_MS = 10_000L;

    private record RotatedTokenCacheEntry(AuthResponse response, long expiresAtMs) {}
    private final ConcurrentHashMap<String, RotatedTokenCacheEntry> recentlyRotatedTokens = new ConcurrentHashMap<>();
    private static final int REFRESH_LOCK_STRIPES = 64;
    private final Object[] refreshTokenLocks = java.util.stream.IntStream.range(0, REFRESH_LOCK_STRIPES)
            .mapToObj(i -> new Object())
            .toArray();

    private final UserRepository userRepository;
    private final UserSessionRepository userSessionRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailService emailService;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final RateLimiterService rateLimiterService;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();

    @Autowired(required = false)
    private ClientIpResolver clientIpResolver;

    @Autowired(required = false)
    private SessionAuthCacheService sessionAuthCacheService;

    public record PendingUserPayload(String username, String email, String passwordHash, String displayName) {}

    public AuthResponse login(LoginRequest request) {
        return login(request, null);
    }

    @Transactional
    public AuthResponse login(LoginRequest request, HttpServletRequest httpRequest) {
        String clientIp = resolveClientIp(httpRequest);
        String identifier = request.getUsernameOrEmail() != null ? request.getUsernameOrEmail().trim() : "";
        String accountKey = "login:acct:" + identifier.toLowerCase();
        String ipKey = "login:ip:" + clientIp;

        if (rateLimiterService != null) {
            if (rateLimiterService.isRateLimited(ipKey, LOGIN_IP_MAX_ATTEMPTS, LOGIN_WINDOW_MS)) {
                long waitSec = rateLimiterService.getRemainingSeconds(ipKey, LOGIN_WINDOW_MS);
                throw new TooManyRequestsException("Bạn đã thử đăng nhập thất bại quá nhiều lần. Vui lòng thử lại sau " + waitSec + " giây.");
            }
            if (!identifier.isBlank() && rateLimiterService.isRateLimited(accountKey, LOGIN_ACCOUNT_MAX_ATTEMPTS, LOGIN_WINDOW_MS)) {
                long waitSec = rateLimiterService.getRemainingSeconds(accountKey, LOGIN_WINDOW_MS);
                throw new TooManyRequestsException("Tài khoản tạm thời bị giới hạn đăng nhập. Vui lòng thử lại sau " + waitSec + " giây.");
            }
        }

        User user = identifier.contains("@")
                ? userRepository.findByEmail(identifier)
                        .or(() -> userRepository.findByUsername(identifier))
                        .orElse(null)
                : userRepository.findByUsername(identifier)
                        .or(() -> userRepository.findByEmail(identifier))
                        .orElse(null);

        // Kiểm tra mật khẩu BCrypt trước để tránh lộ trạng thái khóa tài khoản (Account Enumeration)
        boolean passwordMatches = false;
        if (user != null && user.getPasswordHash() != null
                && (user.getPasswordHash().startsWith("$2a$")
                    || user.getPasswordHash().startsWith("$2b$")
                    || user.getPasswordHash().startsWith("$2y$"))) {
            passwordMatches = passwordEncoder.matches(request.getPassword(), user.getPasswordHash());
        }

        if (user == null || !passwordMatches) {
            if (rateLimiterService != null) {
                rateLimiterService.recordAttempt(ipKey, LOGIN_WINDOW_MS);
                if (!identifier.isBlank()) {
                    rateLimiterService.recordAttempt(accountKey, LOGIN_WINDOW_MS);
                }
            }
            throw new IllegalArgumentException("Tài khoản hoặc mật khẩu không chính xác");
        }

        if (Boolean.FALSE.equals(user.getIsActive())) {
            throw new IllegalStateException("Tài khoản của bạn đã bị khóa bởi Quản trị viên");
        }

        if (rateLimiterService != null) {
            rateLimiterService.reset(ipKey);
            rateLimiterService.reset(accountKey);
        }

        return createSessionAndGenerateTokens(user, httpRequest);
    }

    /**
     * Bước 1 Xác thực Đăng ký qua Gmail:
     * Kiểm tra tính hợp lệ, rate limit IP + email, sinh OTP 6 số, băm HMAC-SHA-256 và gửi mail HTML.
     */
    @Transactional
    public RegisterInitiateResponse initiateRegistration(RegisterRequest request) {
        return initiateRegistration(request, null);
    }

    @Transactional
    public RegisterInitiateResponse initiateRegistration(RegisterRequest request, HttpServletRequest httpRequest) {
        String email = request.getEmail().trim().toLowerCase();
        String username = request.getUsername().trim().toLowerCase();
        enforceOtpRateLimit("otp_init", email, httpRequest);

        if (userRepository.findByUsername(username).isPresent()) {
            throw new IllegalArgumentException("Tên đăng nhập đã tồn tại trong hệ thống");
        }
        if (userRepository.findByEmail(email).isPresent()) {
            throw new IllegalArgumentException("Email đã được đăng ký trong hệ thống");
        }

        String displayName = request.getDisplayName();
        if (displayName == null || displayName.isBlank()) {
            displayName = username;
        }

        String otp = String.format("%06d", secureRandom.nextInt(1_000_000));
        String otpHash = jwtTokenProvider.hashOtp(otp);

        PendingUserPayload payload = new PendingUserPayload(
                username,
                email,
                passwordEncoder.encode(request.getPassword()),
                displayName.trim()
        );

        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new RuntimeException("Lỗi đóng gói thông tin đăng ký", e);
        }

        emailVerificationRepository.findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc(email, "REGISTRATION")
                .ifPresent(old -> {
                    old.setIsUsed(true);
                    emailVerificationRepository.save(old);
                });

        LocalDateTime now = LocalDateTime.now();
        EmailVerification verification = EmailVerification.builder()
                .email(email)
                .otpHash(otpHash)
                .type("REGISTRATION")
                .registrationPayload(payloadJson)
                .expiresAt(now.plusMinutes(5))
                .attempts(0)
                .resendCount(0)
                .lastSentAt(now)
                .isUsed(false)
                .build();

        emailVerificationRepository.save(verification);
        emailService.sendOtpEmail(email, otp, "Xác thực đăng ký tài khoản");

        return RegisterInitiateResponse.builder()
                .message("Mã xác thực gồm 6 chữ số đã được gửi tới email " + email)
                .email(email)
                .expiresInSeconds(300)
                .cooldownSeconds(RESEND_COOLDOWN_SECONDS)
                .build();
    }

    /**
     * Bước 2 Xác thực Đăng ký qua Gmail:
     * Kiểm tra OTP, nếu đúng thì tạo User chính thức, cấp cặp JWT Token và tạo UserSession.
     */
    @Transactional(noRollbackFor = {IllegalArgumentException.class, SecurityException.class})
    public AuthResponse verifyRegistrationOtp(VerifyOtpRequest request, HttpServletRequest httpRequest) {
        String email = request.getEmail().trim().toLowerCase();
        String inputOtp = request.getOtp().trim();

        EmailVerification verification = emailVerificationRepository
                .findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc(email, "REGISTRATION")
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy yêu cầu xác thực hoặc mã đã được sử dụng. Vui lòng thử lại."));

        if (verification.getExpiresAt().isBefore(LocalDateTime.now())) {
            verification.setIsUsed(true);
            emailVerificationRepository.save(verification);
            throw new IllegalArgumentException("Mã xác thực đã hết hạn (quá 5 phút). Vui lòng yêu cầu gửi lại mã mới.");
        }

        if (verification.getAttempts() >= 5) {
            verification.setIsUsed(true);
            emailVerificationRepository.save(verification);
            throw new SecurityException("Bạn đã nhập sai mã quá 5 lần. Yêu cầu xác thực này đã bị hủy bỏ vì lý do an toàn.");
        }

        if (!jwtTokenProvider.verifyOtp(inputOtp, verification.getOtpHash())) {
            verification.setAttempts(verification.getAttempts() + 1);
            emailVerificationRepository.save(verification);
            int remaining = 5 - verification.getAttempts();
            throw new IllegalArgumentException("Mã xác thực không chính xác. Bạn còn " + remaining + " lần thử.");
        }

        verification.setIsUsed(true);
        emailVerificationRepository.save(verification);

        PendingUserPayload payload;
        try {
            payload = objectMapper.readValue(verification.getRegistrationPayload(), PendingUserPayload.class);
        } catch (Exception e) {
            throw new RuntimeException("Lỗi trích xuất thông tin người dùng", e);
        }

        if (userRepository.findByUsername(payload.username()).isPresent()) {
            throw new IllegalArgumentException("Tên đăng nhập đã tồn tại trong hệ thống");
        }
        if (userRepository.findByEmail(payload.email()).isPresent()) {
            throw new IllegalArgumentException("Email đã được đăng ký trong hệ thống");
        }

        User user = User.builder()
                .username(payload.username())
                .email(payload.email())
                .displayName(payload.displayName())
                .passwordHash(payload.passwordHash())
                .role("user")
                .isActive(true)
                .build();

        user = userRepository.save(user);
        log.info("[Auth] User registered and email verified successfully: id={}, username={}",
                user.getId(), user.getUsername());

        return createSessionAndGenerateTokens(user, httpRequest);
    }

    /**
     * Gửi lại mã OTP (Resend OTP) kèm kiểm tra cooldown dựa trên lastSentAt, giới hạn số lần resend và rate limit.
     */
    @Transactional
    public RegisterInitiateResponse resendRegistrationOtp(ResendOtpRequest request) {
        return resendRegistrationOtp(request, null);
    }

    @Transactional
    public RegisterInitiateResponse resendRegistrationOtp(ResendOtpRequest request, HttpServletRequest httpRequest) {
        String email = request.getEmail().trim().toLowerCase();
        enforceOtpRateLimit("otp_resend", email, httpRequest);

        EmailVerification verification = emailVerificationRepository
                .findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc(email, "REGISTRATION")
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin đăng ký chờ xác thực cho email này. Vui lòng điền lại form đăng ký."));

        LocalDateTime lastSent = verification.getLastSentAt() != null
                ? verification.getLastSentAt()
                : verification.getCreatedAt();

        if (lastSent != null && lastSent.plusSeconds(RESEND_COOLDOWN_SECONDS).isAfter(LocalDateTime.now())) {
            throw new IllegalArgumentException("Vui lòng đợi " + RESEND_COOLDOWN_SECONDS + " giây trước khi yêu cầu gửi lại mã mới.");
        }

        int currentResendCount = verification.getResendCount() != null ? verification.getResendCount() : 0;
        if (currentResendCount >= MAX_RESEND_COUNT) {
            throw new IllegalArgumentException("Bạn đã vượt quá số lần gửi lại mã OTP cho phép (tối đa " + MAX_RESEND_COUNT + " lần). Vui lòng thực hiện đăng ký lại.");
        }

        String newOtp = String.format("%06d", secureRandom.nextInt(1_000_000));
        LocalDateTime now = LocalDateTime.now();
        verification.setOtpHash(jwtTokenProvider.hashOtp(newOtp));
        verification.setAttempts(0);
        verification.setResendCount(currentResendCount + 1);
        verification.setLastSentAt(now);
        verification.setExpiresAt(now.plusMinutes(5));
        emailVerificationRepository.save(verification);

        emailService.sendOtpEmail(email, newOtp, "Gửi lại mã xác thực đăng ký");

        return RegisterInitiateResponse.builder()
                .message("Đã gửi mã xác thực mới tới email " + email)
                .email(email)
                .expiresInSeconds(300)
                .cooldownSeconds(RESEND_COOLDOWN_SECONDS)
                .build();
    }

    /**
     * Refresh Token Rotation (RTR) với Theft Detection.
     * BẮT BUỘC noRollbackFor = {SecurityException.class, IllegalStateException.class}
     * để lệnh revokeAllByUserId() khi phát hiện token bị đánh cắp được commit xuống CSDL.
     */
    @Transactional(noRollbackFor = {SecurityException.class, IllegalStateException.class})
    public AuthResponse refreshToken(String rawRefreshToken, HttpServletRequest httpRequest) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new SecurityException("Phiên đăng nhập không tồn tại hoặc đã hết hạn");
        }

        String tokenHash = jwtTokenProvider.hashToken(rawRefreshToken);
        Object lockObj = refreshTokenLocks[Math.floorMod(tokenHash.hashCode(), REFRESH_LOCK_STRIPES)];

        synchronized (lockObj) {
            // Concurrent tab / React StrictMode grace window (10s): trả về token mới đã rotate thay vì báo mất cắp nhầm
            RotatedTokenCacheEntry cachedRotation = recentlyRotatedTokens.get(tokenHash);
            if (cachedRotation != null) {
                if (System.currentTimeMillis() <= cachedRotation.expiresAtMs()) {
                    log.debug("[Auth] Serving recently rotated token within grace window");
                    return cachedRotation.response();
                }
                recentlyRotatedTokens.remove(tokenHash);
            }

            Optional<UserSession> sessionOpt = userSessionRepository.findByTokenHashForUpdate(tokenHash);

            if (sessionOpt.isEmpty()) {
                log.warn("[Auth Security] Unrecognized refresh token attempted");
                throw new SecurityException("Phiên đăng nhập không tồn tại hoặc đã hết hạn");
            }

            UserSession session = sessionOpt.get();

            // Theft Detection: Nếu token đã bị thu hồi trước đó mà lại được gửi lên -> Hủy toàn bộ phiên
            if (Boolean.TRUE.equals(session.getIsRevoked())) {
                Integer compromisedUserId = session.getUser().getId();
                log.error("[Auth Security Alert] Reused revoked token detected for userId={}! Revoking all sessions.", compromisedUserId);
                userSessionRepository.revokeAllByUserId(compromisedUserId);
                if (sessionAuthCacheService != null) {
                    sessionAuthCacheService.evictAllSessions();
                }
                throw new SecurityException("Cảnh báo an toàn: Phát hiện phiên đăng nhập bất thường. Toàn bộ phiên làm việc đã bị thu hồi vì lý do bảo mật.");
            }

            if (session.getExpiresAt().isBefore(LocalDateTime.now())) {
                session.setIsRevoked(true);
                userSessionRepository.save(session);
                if (sessionAuthCacheService != null && session.getId() != null) {
                    sessionAuthCacheService.evictSession(session.getId());
                }
                throw new SecurityException("Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.");
            }

            User user = session.getUser();
            if (Boolean.FALSE.equals(user.getIsActive())) {
                throw new IllegalStateException("Tài khoản của bạn đã bị khóa");
            }

            // Thu hồi token cũ (Rotation)
            session.setIsRevoked(true);
            userSessionRepository.save(session);
            if (sessionAuthCacheService != null && session.getId() != null) {
                sessionAuthCacheService.evictSession(session.getId());
            }

            AuthResponse rotated = createSessionAndGenerateTokens(user, httpRequest);
            if (recentlyRotatedTokens.size() > 500) {
                long nowMs = System.currentTimeMillis();
                recentlyRotatedTokens.entrySet().removeIf(e -> e.getValue().expiresAtMs() < nowMs);
            }
            recentlyRotatedTokens.put(tokenHash, new RotatedTokenCacheEntry(rotated, System.currentTimeMillis() + ROTATION_GRACE_WINDOW_MS));
            return rotated;
        }
    }

    @Transactional
    public void logout(String rawRefreshToken, Integer userId) {
        logout(rawRefreshToken, userId, null);
    }

    @Transactional
    public void logout(String rawRefreshToken, Integer userId, Long sessionId) {
        if (rawRefreshToken != null && !rawRefreshToken.isBlank()) {
            String tokenHash = jwtTokenProvider.hashToken(rawRefreshToken);
            userSessionRepository.findByTokenHash(tokenHash).ifPresent(s -> {
                s.setIsRevoked(true);
                userSessionRepository.save(s);
                if (sessionAuthCacheService != null && s.getId() != null) {
                    sessionAuthCacheService.evictSession(s.getId());
                }
            });
        }
        if (sessionId != null) {
            userSessionRepository.findById(sessionId).ifPresent(s -> {
                if (userId == null || (s.getUser() != null && userId.equals(s.getUser().getId()))) {
                    s.setIsRevoked(true);
                    userSessionRepository.save(s);
                }
            });
            if (sessionAuthCacheService != null) {
                sessionAuthCacheService.evictSession(sessionId);
            }
        }
        log.info("[Auth] User logged out: userId={}, sessionId={}", userId, sessionId);
    }

    @Transactional(readOnly = true)
    public List<UserSessionDTO> getActiveSessions(Integer userId, String currentRawRefreshToken, Long currentSessionId) {
        String currentHash = currentRawRefreshToken != null && !currentRawRefreshToken.isBlank()
                ? jwtTokenProvider.hashToken(currentRawRefreshToken)
                : null;

        List<UserSession> sessions = userSessionRepository
                .findByUserIdAndIsRevokedFalseAndExpiresAtAfterOrderByLastActiveAtDesc(userId, LocalDateTime.now());

        return sessions.stream().map(s -> {
            boolean isCurrentByToken = currentHash != null && currentHash.equals(s.getTokenHash());
            boolean isCurrentBySid = currentSessionId != null && currentSessionId.equals(s.getId());
            return UserSessionDTO.builder()
                    .id(s.getId())
                    .deviceInfo(s.getDeviceInfo())
                    .ipAddress(maskIp(s.getIpAddress()))
                    .createdAt(s.getCreatedAt())
                    .lastActiveAt(s.getLastActiveAt())
                    .isCurrent(isCurrentByToken || isCurrentBySid)
                    .build();
        }).collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<UserSessionDTO> getActiveSessions(Integer userId, String currentRawRefreshToken) {
        return getActiveSessions(userId, currentRawRefreshToken, null);
    }

    @Transactional
    public void revokeSession(Integer userId, Long sessionId) {
        UserSession session = userSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phiên đăng nhập #" + sessionId));

        if (!session.getUser().getId().equals(userId)) {
            throw new SecurityException("Bạn không có quyền thu hồi phiên đăng nhập của người khác");
        }

        session.setIsRevoked(true);
        userSessionRepository.save(session);
        if (sessionAuthCacheService != null) {
            sessionAuthCacheService.evictSession(sessionId);
        }
        log.info("[Auth] Session revoked: id={} for userId={}", sessionId, userId);
    }

    @Transactional
    public void revokeAllOtherSessions(Integer userId, String currentRawRefreshToken) {
        revokeAllOtherSessions(userId, currentRawRefreshToken, null);
    }

    @Transactional
    public void revokeAllOtherSessions(Integer userId, String currentRawRefreshToken, Long currentSessionId) {
        if (currentRawRefreshToken != null && !currentRawRefreshToken.isBlank()) {
            String currentHash = jwtTokenProvider.hashToken(currentRawRefreshToken);
            Optional<UserSession> current = userSessionRepository.findByTokenHash(currentHash);
            if (current.isPresent() && current.get().getUser().getId().equals(userId)) {
                userSessionRepository.revokeAllOtherSessions(userId, current.get().getId());
                if (sessionAuthCacheService != null) {
                    sessionAuthCacheService.evictAllSessions();
                }
                log.info("[Auth] Revoked all other sessions for userId={}, keeping sessionId={}", userId, current.get().getId());
                return;
            }
        }
        if (currentSessionId != null) {
            userSessionRepository.revokeAllOtherSessions(userId, currentSessionId);
            if (sessionAuthCacheService != null) {
                sessionAuthCacheService.evictAllSessions();
            }
            log.info("[Auth] Revoked all other sessions for userId={}, keeping sessionId={}", userId, currentSessionId);
            return;
        }
        userSessionRepository.revokeAllByUserId(userId);
        if (sessionAuthCacheService != null) {
            sessionAuthCacheService.evictAllSessions();
        }
    }

    @Transactional
    public void changePassword(Integer userId, Long currentSessionId, ChangePasswordRequest req) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài khoản người dùng"));

        if (user.getPasswordHash() == null || !passwordEncoder.matches(req.getCurrentPassword(), user.getPasswordHash())) {
            throw new IllegalArgumentException("Mật khẩu hiện tại không chính xác");
        }
        if (passwordEncoder.matches(req.getNewPassword(), user.getPasswordHash())) {
            throw new IllegalArgumentException("Mật khẩu mới không được trùng với mật khẩu hiện tại");
        }

        user.setPasswordHash(passwordEncoder.encode(req.getNewPassword()));
        userRepository.save(user);

        if (currentSessionId != null) {
            userSessionRepository.revokeAllOtherSessions(userId, currentSessionId);
        } else {
            userSessionRepository.revokeAllByUserId(userId);
        }
        if (sessionAuthCacheService != null) {
            sessionAuthCacheService.evictAllSessions();
        }
        log.info("[Auth] User changed password and revoked other sessions: userId={}", userId);
    }

    @Transactional
    public RegisterInitiateResponse initiateForgotPassword(ForgotPasswordRequest req) {
        return initiateForgotPassword(req, null);
    }

    @Transactional
    public RegisterInitiateResponse initiateForgotPassword(ForgotPasswordRequest req, HttpServletRequest httpRequest) {
        String email = req.getEmail().trim().toLowerCase();
        enforceOtpRateLimit("forgot_pwd", email, httpRequest);
        if (rateLimiterService != null) {
            String cooldownKey = "forgot_pwd_cd:" + email;
            if (!rateLimiterService.tryConsume(cooldownKey, 1, 60_000L)) {
                long wait = rateLimiterService.getRemainingSeconds(cooldownKey, 60_000L);
                throw new TooManyRequestsException("Vui lòng đợi " + wait + " giây trước khi yêu cầu lại mã OTP khôi phục mật khẩu.");
            }
        }

        userRepository.findByEmail(email).ifPresent(user -> {
            if (Boolean.TRUE.equals(user.getIsActive())) {
                emailVerificationRepository
                        .findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc(email, "FORGOT_PASSWORD")
                        .ifPresent(old -> {
                            old.setIsUsed(true);
                            emailVerificationRepository.save(old);
                        });

                String otp = String.format("%06d", secureRandom.nextInt(1_000_000));
                LocalDateTime now = LocalDateTime.now();
                EmailVerification verification = EmailVerification.builder()
                        .email(email)
                        .otpHash(jwtTokenProvider.hashOtp(otp))
                        .type("FORGOT_PASSWORD")
                        .expiresAt(now.plusMinutes(5))
                        .attempts(0)
                        .resendCount(0)
                        .lastSentAt(now)
                        .isUsed(false)
                        .build();
                emailVerificationRepository.save(verification);
                emailService.sendOtpEmail(email, otp, "Khôi phục mật khẩu");
            }
        });

        // Trả thông báo đồng nhất để chống lộ thông tin email đã đăng ký (User Enumeration)
        return RegisterInitiateResponse.builder()
                .message("Nếu email tồn tại trong hệ thống, mã OTP đặt lại mật khẩu đã được gửi.")
                .email(email)
                .expiresInSeconds(300)
                .cooldownSeconds(RESEND_COOLDOWN_SECONDS)
                .build();
    }

    @Transactional(noRollbackFor = {IllegalArgumentException.class, SecurityException.class})
    public void resetPassword(ResetPasswordRequest req) {
        String email = req.getEmail().trim().toLowerCase();
        String inputOtp = req.getOtp().trim();

        EmailVerification verification = emailVerificationRepository
                .findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc(email, "FORGOT_PASSWORD")
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy yêu cầu đặt lại mật khẩu hoặc mã đã được sử dụng."));

        if (verification.getExpiresAt().isBefore(LocalDateTime.now())) {
            verification.setIsUsed(true);
            emailVerificationRepository.save(verification);
            throw new IllegalArgumentException("Mã xác thực đã hết hạn. Vui lòng yêu cầu mã mới.");
        }

        if (verification.getAttempts() >= 5) {
            verification.setIsUsed(true);
            emailVerificationRepository.save(verification);
            throw new SecurityException("Bạn đã nhập sai mã quá 5 lần. Yêu cầu đã bị hủy bỏ vì lý do an toàn.");
        }

        if (!jwtTokenProvider.verifyOtp(inputOtp, verification.getOtpHash())) {
            verification.setAttempts(verification.getAttempts() + 1);
            emailVerificationRepository.save(verification);
            int remaining = 5 - verification.getAttempts();
            throw new IllegalArgumentException("Mã xác thực không chính xác. Bạn còn " + remaining + " lần thử.");
        }

        verification.setIsUsed(true);
        emailVerificationRepository.save(verification);

        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài khoản người dùng"));

        user.setPasswordHash(passwordEncoder.encode(req.getNewPassword()));
        userRepository.save(user);

        // Thu hồi toàn bộ phiên đăng nhập cũ sau khi đặt lại mật khẩu
        userSessionRepository.revokeAllByUserId(user.getId());
        if (sessionAuthCacheService != null) {
            sessionAuthCacheService.evictAllSessions();
        }
        log.info("[Auth] Password reset successfully and all sessions revoked for userId={}", user.getId());
    }

    public AuthResponse.UserSummary getMe(String username) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin người dùng"));
        return toUserSummary(user);
    }

    @Transactional
    public AuthResponse.UserSummary updateProfile(Integer userId, String displayName) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin người dùng"));
        if (displayName == null || displayName.trim().length() < 2) {
            throw new IllegalArgumentException("Tên hiển thị phải có ít nhất 2 ký tự");
        }
        user.setDisplayName(displayName.trim());
        User saved = userRepository.save(user);
        log.info("[Auth] Profile updated for userId={}: displayName='{}'", userId, saved.getDisplayName());
        return toUserSummary(saved);
    }

    private void enforceOtpRateLimit(String prefix, String email, HttpServletRequest httpRequest) {
        if (rateLimiterService == null) return;
        String ipKey = prefix + ":ip:" + resolveClientIp(httpRequest);
        String emailKey = prefix + ":email:" + email;

        if (!rateLimiterService.tryConsume(ipKey, OTP_IP_MAX_ATTEMPTS, OTP_WINDOW_MS)) {
            long wait = rateLimiterService.getRemainingSeconds(ipKey, OTP_WINDOW_MS);
            throw new TooManyRequestsException("Bạn đã gửi quá nhiều yêu cầu OTP từ địa chỉ IP này. Vui lòng thử lại sau " + wait + " giây.");
        }
        if (!rateLimiterService.tryConsume(emailKey, OTP_EMAIL_MAX_ATTEMPTS, OTP_WINDOW_MS)) {
            long wait = rateLimiterService.getRemainingSeconds(emailKey, OTP_WINDOW_MS);
            throw new TooManyRequestsException("Email này đã yêu cầu mã OTP quá nhiều lần. Vui lòng thử lại sau " + wait + " giây.");
        }
    }

    private AuthResponse createSessionAndGenerateTokens(User user, HttpServletRequest httpRequest) {
        String rawRefreshToken = jwtTokenProvider.generateRefreshToken();
        String tokenHash = jwtTokenProvider.hashToken(rawRefreshToken);

        LocalDateTime expiresAt = LocalDateTime.now().plusDays(7);

        UserSession session = UserSession.builder()
                .user(user)
                .tokenHash(tokenHash)
                .deviceInfo(parseDeviceInfo(httpRequest))
                .ipAddress(resolveClientIp(httpRequest))
                .expiresAt(expiresAt)
                .isRevoked(false)
                .build();

        UserSession savedSession = userSessionRepository.save(session);
        Long sessionId = (savedSession != null && savedSession.getId() != null)
                ? savedSession.getId()
                : session.getId();

        String accessToken = sessionId != null
                ? jwtTokenProvider.generateToken(user, sessionId)
                : jwtTokenProvider.generateToken(user);

        log.info("[Auth] Session created: id={}, user={}, device={}", sessionId, user.getUsername(), session.getDeviceInfo());

        return toAuthResponse(accessToken, rawRefreshToken, user);
    }

    private AuthResponse toAuthResponse(String accessToken, String rawRefreshToken, User user) {
        return AuthResponse.builder()
                .token(accessToken)
                .accessToken(accessToken)
                .refreshToken(rawRefreshToken)
                .expiresIn(jwtTokenProvider.getJwtExpirationMs() / 1000)
                .tokenType("Bearer")
                .user(toUserSummary(user))
                .build();
    }

    private AuthResponse.UserSummary toUserSummary(User user) {
        return AuthResponse.UserSummary.builder()
                .id(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .displayName(user.getDisplayName())
                .role(user.getRole())
                .isActive(user.getIsActive())
                .build();
    }

    private String parseDeviceInfo(HttpServletRequest request) {
        if (request == null) return "Trình duyệt Web";
        String ua = request.getHeader("User-Agent");
        if (ua == null || ua.isBlank()) return "Trình duyệt Web";

        String os = "Thiết bị khác";
        if (ua.contains("Windows")) os = "Windows PC";
        else if (ua.contains("Macintosh") || ua.contains("Mac OS")) os = "macOS";
        else if (ua.contains("iPhone")) os = "iPhone";
        else if (ua.contains("iPad")) os = "iPad";
        else if (ua.contains("Android")) os = "Android";
        else if (ua.contains("Linux")) os = "Linux PC";

        String browser = "Browser";
        if (ua.contains("Edg/")) browser = "Edge";
        else if (ua.contains("Chrome/")) browser = "Chrome";
        else if (ua.contains("Safari/") && !ua.contains("Chrome/")) browser = "Safari";
        else if (ua.contains("Firefox/")) browser = "Firefox";

        return os + " • " + browser;
    }

    private String resolveClientIp(HttpServletRequest request) {
        if (clientIpResolver != null) {
            return request != null
                    ? clientIpResolver.resolveClientIp(request)
                    : clientIpResolver.resolveCurrentClientIp();
        }
        if (request != null && request.getRemoteAddr() != null && !request.getRemoteAddr().isBlank()) {
            return request.getRemoteAddr();
        }
        return "127.0.0.1";
    }

    private String maskIp(String ip) {
        if (ip == null || ip.isBlank() || "127.0.0.1".equals(ip) || "0:0:0:0:0:0:0:1".equals(ip)) {
            return "127.0.0.1 (Local)";
        }
        String[] parts = ip.split("\\.");
        if (parts.length == 4) {
            return parts[0] + "." + parts[1] + ".*.*";
        }
        return ip;
    }
}
