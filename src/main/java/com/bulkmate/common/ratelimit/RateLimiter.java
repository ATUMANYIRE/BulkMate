package com.bulkmate.common.ratelimit;

import java.time.Duration;

public interface RateLimiter {
    /** @return true when the call is within the limit for the current window. */
    boolean tryAcquire(String key, int limit, Duration window);
}
