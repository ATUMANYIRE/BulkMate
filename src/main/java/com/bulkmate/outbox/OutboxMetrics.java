package com.bulkmate.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Queue depth per status, age of the oldest waiting event, and per-type outcome counters and handler timers. The database is read at
 * most once every few seconds however often it is scraped.
 */
@Component
@RequiredArgsConstructor
public class OutboxMetrics {
    private static final long CACHE_NANOS = Duration.ofSeconds(5).toNanos();
    private final MeterRegistry registry;
    private final OutboxStore store;
    private final Clock clock;
    private volatile Snapshot cached;
    private volatile long cachedAt;

    record Snapshot(Map<OutboxStatus, Long> counts, double oldestWaitingSeconds) {}

    @PostConstruct
    void register() {
        for (OutboxStatus s : OutboxStatus.values()) {
            Gauge.builder("bulkmate.outbox.events", () -> snapshot().counts().getOrDefault(s, 0L)).tag("status", s.name())
                    .description("Outbox events by status").register(registry);
        }
        Gauge.builder("bulkmate.outbox.oldest.waiting.age.seconds", () -> snapshot().oldestWaitingSeconds())
                .description("Age of the oldest event that is due but not finished").register(registry);
    }

    public Snapshot snapshot() {
        long now = System.nanoTime();
        Snapshot s = cached;
        if (s != null && now - cachedAt < CACHE_NANOS) return s;
        try {
            Instant t = Instant.now(clock);
            double age = store.oldestWaiting(t).map(i -> Math.max(0, Duration.between(i, t).toMillis() / 1000.0)).orElse(0.0);
            s = new Snapshot(store.countsByStatus(), age);
        } catch (RuntimeException e) {
            return cached != null ? cached : new Snapshot(Map.of(), Double.NaN);   // database unreachable: report stale/NaN, never throw into a scrape
        }
        cached = s;
        cachedAt = now;
        return s;
    }

    public void outcome(String type, String outcome) {
        registry.counter("bulkmate.outbox.processed", "type", type, "outcome", outcome).increment();
    }

    public Timer.Sample start() {
        return Timer.start(registry);
    }

    public void stop(Timer.Sample sample, String type, String outcome) {
        sample.stop(registry.timer("bulkmate.outbox.handler", "type", type, "outcome", outcome));
    }

    public void leaseRecovered(String type) {
        registry.counter("bulkmate.outbox.lease.recovered", "type", type).increment();
    }
}
