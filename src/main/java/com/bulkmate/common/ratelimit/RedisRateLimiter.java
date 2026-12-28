package com.bulkmate.common.ratelimit;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Fixed-window counter in Redis, shared across instances. If Redis is unreachable it degrades to a per-instance
 * in-memory window instead of failing open: limits stay enforced, just not cluster-wide.
 */
@Slf4j
@Component
public class RedisRateLimiter implements RateLimiter {
    private final StringRedisTemplate redis;
    private final Map<String, long[]> local = new ConcurrentHashMap<>();

    public RedisRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public boolean tryAcquire(String key, int limit, Duration window) {
        try {
            String k = "rl:" + key;
            // SET NX EX then INCR: the TTL is always set atomically with creation, so a crash can never leave a permanent key.
            redis.opsForValue().setIfAbsent(k, "0", window);
            Long n = redis.opsForValue().increment(k);
            return n != null && n <= limit;
        } catch (Exception e) {
            log.warn("Redis rate limiter unavailable, using local window: {}", e.getClass().getSimpleName());
            return localAcquire(key, limit, window);
        }
    }

    private boolean localAcquire(String key, int limit, Duration window) {
        long now = System.currentTimeMillis();
        long[] w = local.compute(key, (k, cur) -> {
            if (cur == null || now - cur[0] >= window.toMillis()) return new long[]{now, 1};
            cur[1]++;
            return cur;
        });
        if (local.size() > 50_000) local.entrySet().removeIf(e -> now - e.getValue()[0] >= window.toMillis());
        return w[1] <= limit;
    }
}
