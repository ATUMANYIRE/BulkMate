package com.bulkmate.identity;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Spots one address failing against many different accounts (password spraying / credential stuffing). A signal for alerting, not a block:
 * blocking is the job of the rate limiter and the per-account lockout. State is in memory and per instance, bounded in size.
 * shortcut: not shared between instances, so a distributed attack is only seen per instance; move to Redis if that matters.
 */
@Component
public class LoginAnomalyDetector {
    static final int MIN_FAILURES = 8, MIN_ACCOUNTS = 4;
    static final Duration WINDOW = Duration.ofMinutes(10);
    private static final int MAX_ADDRESSES = 10_000;
    private final Clock clock;
    private final Map<String, Window> byAddress = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Window> e) {
            return size() > MAX_ADDRESSES;
        }
    };

    LoginAnomalyDetector(Clock clock) {
        this.clock = clock;
    }

    private static final class Window {
        final ArrayDeque<long[]> hits = new ArrayDeque<>();      // {epochMillis, identifierHash}
        long reportedAt;
    }

    /** @return true once per window when the pattern is reached. {@code identifier} is hashed, never stored. */
    public synchronized boolean failure(String address, String identifier) {
        if (address == null) return false;
        long now = clock.millis(), cutoff = now - WINDOW.toMillis();
        Window w = byAddress.computeIfAbsent(address, a -> new Window());
        while (!w.hits.isEmpty() && w.hits.peekFirst()[0] < cutoff) w.hits.pollFirst();
        w.hits.addLast(new long[]{now, identifier == null ? 0 : identifier.trim().toLowerCase().hashCode()});
        Set<Long> accounts = new HashSet<>();
        w.hits.forEach(h -> accounts.add(h[1]));
        if (w.hits.size() >= MIN_FAILURES && accounts.size() >= MIN_ACCOUNTS && w.reportedAt < cutoff) {
            w.reportedAt = now;
            return true;
        }
        return false;
    }
}
