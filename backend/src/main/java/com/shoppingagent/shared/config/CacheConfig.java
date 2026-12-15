package com.shoppingagent.shared.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.cache.support.SimpleCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;

/**
 * Cấu hình Cache dùng Caffeine với giới hạn số lượng phần tử và thời gian sống (TTL),
 * tránh rò rỉ bộ nhớ (OOM) và đảm bảo dữ liệu trạng thái người dùng/phiên luôn được làm mới.
 */
@Configuration
public class CacheConfig {

    @Bean
    public CacheManager cacheManager() {
        SimpleCacheManager manager = new SimpleCacheManager();
        manager.setCaches(List.of(
                buildCache("userAuthStatus", 10_000, Duration.ofSeconds(60)),
                buildCache("sessionStatus", 50_000, Duration.ofMinutes(15)),
                buildCache("queryCriteria", 1_000, Duration.ofMinutes(30)),
                buildCache("productDetails", 2_000, Duration.ofMinutes(15)),
                buildCache("productCatalog", 100, Duration.ofMinutes(10)),
                buildCache("featuredProducts", 50, Duration.ofMinutes(15)),
                buildCache("categories", 200, Duration.ofMinutes(30)),
                buildCache("categoryFacets", 200, Duration.ofMinutes(30)),
                buildCache("categoryWeights", 200, Duration.ofMinutes(30)),
                buildCache("adminSystemStats", 20, Duration.ofMinutes(5)),
                buildCache("adminDashboardStats", 20, Duration.ofMinutes(5)),
                buildCache("adminBenchmarkStats", 10, Duration.ofMinutes(5))
        ));
        return manager;
    }

    private CaffeineCache buildCache(String name, long maxSize, Duration ttl) {
        return new CaffeineCache(name, Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .build());
    }
}
