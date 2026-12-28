package com.bulkmate.common.metrics;

import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.payments.PaymentIntent;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Business-level gauges (how many groups / payments are in each state, how many refunds are waiting) and group outcome counters.
 * Gauges read a snapshot refreshed at most every 15 s, so scraping never turns into a query per scrape per series.
 */
@Component
public class BusinessMetrics {
    private static final long TTL_MS = 15_000;
    private record Snapshot(Map<String, Long> groups, Map<String, Long> intents, long pendingRefunds) {}

    private final JdbcTemplate jdbc;
    private final MeterRegistry registry;
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(new Snapshot(Map.of(), Map.of(), 0));
    private final AtomicLong loadedAt = new AtomicLong();

    public BusinessMetrics(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
        for (GroupStatus s : GroupStatus.values()) Gauge.builder("bulkmate.groups", () -> get().groups().getOrDefault(s.name(), 0L)).tag("status", s.name()).register(registry);
        for (PaymentIntent.Status s : PaymentIntent.Status.values()) Gauge.builder("bulkmate.payment.intents", () -> get().intents().getOrDefault(s.name(), 0L)).tag("status", s.name()).register(registry);
        Gauge.builder("bulkmate.refunds.pending", () -> get().pendingRefunds()).register(registry);
    }

    private Snapshot get() {
        long now = System.currentTimeMillis();
        if (now - loadedAt.get() > TTL_MS) {
            loadedAt.set(now);                          // set first: a failing query is not retried on every scrape
            try {
                Map<String, Long> g = new java.util.HashMap<>(), i = new java.util.HashMap<>();
                jdbc.query("SELECT status, count(*) FROM buying_groups GROUP BY status", rs -> { g.put(rs.getString(1), rs.getLong(2)); });
                jdbc.query("SELECT status, count(*) FROM payment_intents GROUP BY status", rs -> { i.put(rs.getString(1), rs.getLong(2)); });
                long pending = jdbc.queryForObject("SELECT count(*) FROM refunds WHERE status = 'PENDING'", Long.class);
                snapshot.set(new Snapshot(g, i, pending));
            } catch (RuntimeException e) {
                // keep the previous snapshot; a database problem is reported by the health indicators, not by metrics code
            }
        }
        return snapshot.get();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void completed(DomainEvents.GroupCompleted e) {
        registry.counter("bulkmate.groups.finished", "outcome", "completed").increment();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void failed(DomainEvents.GroupFailed e) {
        registry.counter("bulkmate.groups.finished", "outcome", "failed").increment();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void cancelled(DomainEvents.GroupCancelled e) {
        registry.counter("bulkmate.groups.finished", "outcome", "cancelled").increment();
    }

    public void paymentTransition(PaymentIntent.Status from, PaymentIntent.Status to, java.time.Instant createdAt, java.time.Instant now) {
        registry.counter("bulkmate.payment.transitions", "from", from.name(), "to", to.name()).increment();
        if (to == PaymentIntent.Status.SUCCEEDED && createdAt != null) registry.timer("bulkmate.payment.confirmation").record(Duration.between(createdAt, now));
    }

    public void refundFinished(boolean succeeded, java.time.Instant createdAt, java.time.Instant now) {
        registry.counter("bulkmate.refunds", "outcome", succeeded ? "succeeded" : "failed").increment();
        if (createdAt != null) registry.timer("bulkmate.refund.processing", "outcome", succeeded ? "succeeded" : "failed").record(Duration.between(createdAt, now));
    }

    public void webhook(String provider, String outcome, long nanos) {
        registry.counter("bulkmate.webhooks", "provider", provider, "outcome", outcome).increment();
        registry.timer("bulkmate.webhook.processing", "provider", provider).record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }
}
