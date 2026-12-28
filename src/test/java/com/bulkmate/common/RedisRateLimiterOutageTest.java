package com.bulkmate.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bulkmate.common.ratelimit.RedisRateLimiter;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Redis is down: the limiter neither throws into the request nor opens the gate; it keeps enforcing the limit per instance. */
class RedisRateLimiterOutageTest {
    @Test
    void whenRedisIsUnreachableTheLimitIsStillEnforcedLocally() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("connection refused"));
        RedisRateLimiter limiter = new RedisRateLimiter(redis);

        for (int i = 0; i < 3; i++) assertThat(limiter.tryAcquire("login:1.2.3.4", 3, Duration.ofMinutes(1))).as("request %d", i + 1).isTrue();
        assertThat(limiter.tryAcquire("login:1.2.3.4", 3, Duration.ofMinutes(1))).as("over the limit: refused, not failed open").isFalse();
        assertThat(limiter.tryAcquire("login:5.6.7.8", 3, Duration.ofMinutes(1))).as("other callers are unaffected").isTrue();
    }
}
