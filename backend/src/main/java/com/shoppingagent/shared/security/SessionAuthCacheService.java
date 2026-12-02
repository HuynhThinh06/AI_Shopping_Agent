package com.shoppingagent.shared.security;

import com.shoppingagent.auth.UserSessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Cache trạng thái phiên đăng nhập (UserSession) để thu hồi Access Token tức thời
 * khi người dùng đăng xuất hoặc thu hồi phiên từ xa mà không gây tải liên tục lên DB.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionAuthCacheService {

    private final UserSessionRepository userSessionRepository;

    @Transactional(readOnly = true)
    @Cacheable(value = "sessionStatus", key = "#sessionId")
    public boolean isSessionActive(Long sessionId) {
        if (sessionId == null) {
            return false;
        }
        return userSessionRepository.findById(sessionId)
                .map(s -> !Boolean.TRUE.equals(s.getIsRevoked())
                        && s.getExpiresAt() != null
                        && s.getExpiresAt().isAfter(LocalDateTime.now()))
                .orElse(false);
    }

    @CacheEvict(value = "sessionStatus", key = "#sessionId")
    public void evictSession(Long sessionId) {
        if (sessionId != null) {
            log.debug("[SessionCache] Evicted sessionStatus cache for sessionId={}", sessionId);
        }
    }

    @CacheEvict(value = "sessionStatus", allEntries = true)
    public void evictAllSessions() {
        log.debug("[SessionCache] Evicted all sessionStatus caches");
    }
}
