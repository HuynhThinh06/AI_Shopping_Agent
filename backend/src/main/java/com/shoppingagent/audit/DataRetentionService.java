package com.shoppingagent.audit;

import com.shoppingagent.admin.LlmRequestLogRepository;
import com.shoppingagent.auth.EmailVerificationRepository;
import com.shoppingagent.auth.UserSessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Tự động dọn dẹp dữ liệu phiên, mã OTP hết hạn và nhật ký LLM cũ nhằm bảo vệ quyền riêng tư
 * và kiểm soát dung lượng cơ sở dữ liệu.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataRetentionService {

    public static final int SESSION_RETENTION_DAYS = 30;
    public static final int OTP_RETENTION_DAYS = 1;
    public static final int LLM_LOG_RETENTION_DAYS = 90;

    private final UserSessionRepository userSessionRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final LlmRequestLogRepository llmRequestLogRepository;

    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Ho_Chi_Minh")
    @Transactional
    public void purgeExpiredSecurityAndTelemetryData() {
        LocalDateTime now = LocalDateTime.now();
        int deletedSessions = userSessionRepository.deleteExpiredOrRevokedBefore(now.minusDays(SESSION_RETENTION_DAYS));
        int deletedOtps = emailVerificationRepository.deleteExpiredOrUsedBefore(now.minusDays(OTP_RETENTION_DAYS));
        int deletedLlmLogs = llmRequestLogRepository.deleteByCreatedAtBefore(now.minusDays(LLM_LOG_RETENTION_DAYS));

        if (deletedSessions > 0 || deletedOtps > 0 || deletedLlmLogs > 0) {
            log.info("[DataRetention] Purged {} expired sessions, {} old OTP records, {} old LLM logs",
                    deletedSessions, deletedOtps, deletedLlmLogs);
        }
    }
}
