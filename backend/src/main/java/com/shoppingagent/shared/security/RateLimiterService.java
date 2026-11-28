package com.shoppingagent.shared.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Service quản lý giới hạn tần suất (Sliding-Window Rate Limiter) dùng Caffeine có TTL và giới hạn bộ nhớ.
 * Phòng chống Brute Force, Credential Stuffing, OTP Spam và lạm dụng API LLM tốn chi phí.
 */
@Slf4j
@Service
public class RateLimiterService {

    private static final int DEFAULT_MAX_ATTEMPTS = 5;
    private static final long DEFAULT_WINDOW_MS = 60_000L; // 1 phút (60 giây)

    private final Cache<String, Deque<Long>> attemptStore = Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterAccess(Duration.ofMinutes(15))
            .build();

    public boolean isRateLimited(String key) {
        return isRateLimited(key, DEFAULT_MAX_ATTEMPTS, DEFAULT_WINDOW_MS);
    }

    public boolean isRateLimited(String key, int maxAttempts, long windowMs) {
        if (key == null || key.isBlank()) return false;
        long now = System.currentTimeMillis();

        Deque<Long> timestamps = attemptStore.getIfPresent(key);
        if (timestamps == null) return false;

        synchronized (timestamps) {
            pruneExpired(timestamps, now, windowMs);
            return timestamps.size() >= maxAttempts;
        }
    }

    public void recordFailedAttempt(String key) {
        recordAttempt(key, DEFAULT_WINDOW_MS);
    }

    public void recordAttempt(String key, long windowMs) {
        if (key == null || key.isBlank()) return;
        long now = System.currentTimeMillis();

        Deque<Long> timestamps = attemptStore.get(key, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            pruneExpired(timestamps, now, windowMs);
            timestamps.addLast(now);
            log.warn("[RateLimiter] Key '{}' recorded attempt ({} in window)", key, timestamps.size());
        }
    }

    /**
     * Kiểm tra và tiêu thụ 1 lượt gọi một cách nguyên tử (atomic) cho các endpoint công khai/AI.
     * @return true nếu được phép đi tiếp, false nếu đã vượt giới hạn
     */
    public boolean tryConsume(String key, int maxAttempts, long windowMs) {
        if (key == null || key.isBlank()) return true;
        long now = System.currentTimeMillis();

        Deque<Long> timestamps = attemptStore.get(key, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            pruneExpired(timestamps, now, windowMs);
            if (timestamps.size() >= maxAttempts) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    public void reset(String key) {
        if (key != null) {
            attemptStore.invalidate(key);
        }
    }

    public long getRemainingSeconds(String key) {
        return getRemainingSeconds(key, DEFAULT_WINDOW_MS);
    }

    public long getRemainingSeconds(String key, long windowMs) {
        if (key == null) return 0;
        Deque<Long> timestamps = attemptStore.getIfPresent(key);
        if (timestamps == null) return 0;

        synchronized (timestamps) {
            pruneExpired(timestamps, System.currentTimeMillis(), windowMs);
            Long oldest = timestamps.peekFirst();
            if (oldest == null) return 0;
            long elapsed = System.currentTimeMillis() - oldest;
            return Math.max(1, (windowMs - elapsed) / 1000);
        }
    }

    private void pruneExpired(Deque<Long> timestamps, long now, long windowMs) {
        while (!timestamps.isEmpty() && (now - timestamps.peekFirst()) > windowMs) {
            timestamps.pollFirst();
        }
    }
}
