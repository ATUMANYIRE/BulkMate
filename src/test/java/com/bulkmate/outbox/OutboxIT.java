package com.bulkmate.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.outbox.OutboxPayloads.ReconciliationRun;
import com.bulkmate.support.IntegrationTest;
import com.bulkmate.support.MutableClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The outbox on real PostgreSQL. The processor under test is built here around a scripted handler (so success, failure and slowness are
 * controlled) but uses the real store, retry policies, metrics and clock.
 */
class OutboxIT extends IntegrationTest {
    @Autowired OutboxService outbox;
    @Autowired OutboxStore store;
    @Autowired OutboxMetrics metrics;
    @Autowired BulkMateProperties props;
    @Autowired MutableClock clock;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    /** Handler whose behaviour each test scripts; it takes the RECONCILIATION_RUN slot of a private processor. */
    static class Scripted implements OutboxHandler {
        final List<UUID> seen = new ArrayList<>();
        Consumer<OutboxEvent> behaviour = e -> { };

        @Override
        public OutboxEventType type() {
            return OutboxEventType.RECONCILIATION_RUN;
        }

        @Override
        public void handle(OutboxEvent e) {
            seen.add(e.id());
            behaviour.accept(e);
        }
    }

    Scripted handler;
    OutboxProcessor processor;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM outbox_events");        // each test starts from an empty queue (the shared database may hold events from other classes)
        handler = new Scripted();
        processor = new OutboxProcessor(store, List.of(handler), new RetryPolicies(props), metrics, props, clock);
    }

    private UUID enqueue(String key) {
        UUID agg = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", agg, new ReconciliationRun("ALL", key), key));
        return jdbc.queryForObject("SELECT id FROM outbox_events WHERE dedupe_key = ?", UUID.class, key);
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, id);
    }

    private int attempts(UUID id) {
        return jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE id = ?", Integer.class, id);
    }

    @Test
    void anEventIsOnlyCreatedIfTheBusinessTransactionCommits() {
        String key = "rollback-" + UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", UUID.randomUUID(), new ReconciliationRun("ALL", key), key);
            throw new IllegalStateException("business failure after enqueue");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE dedupe_key = ?", Long.class, key)).isZero();
        assertThat(processor.drain()).isZero();
    }

    @Test
    void enqueueRequiresAnOpenTransactionAndTheRightPayloadType() {
        assertThatThrownBy(() -> outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", UUID.randomUUID(), new ReconciliationRun("ALL", "x"), "no-tx"))
                .as("an event outside a transaction could survive a rollback").isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", UUID.randomUUID(), "not the payload class", "bad-type")))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void sameDedupeKeyIsStoredOnce() {
        String key = "dedupe-" + UUID.randomUUID();
        boolean[] first = new boolean[2];
        for (int i = 0; i < 2; i++) {
            int n = i;
            tx.executeWithoutResult(s -> first[n] = outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", UUID.randomUUID(), new ReconciliationRun("ALL", key), key));
        }
        assertThat(first).containsExactly(true, false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE dedupe_key = ?", Long.class, key)).isEqualTo(1);
    }

    @Test
    void successCompletesTheEventOnce() {
        UUID id = enqueue("ok-" + UUID.randomUUID());
        assertThat(processor.drain()).isEqualTo(1);
        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(attempts(id)).isEqualTo(1);
        assertThat(processor.drain()).as("nothing left to do").isZero();
        assertThat(handler.seen).containsExactly(id);
    }

    @Test
    void retryableFailureBacksOffThenSucceeds() {
        UUID id = enqueue("retry-" + UUID.randomUUID());
        AtomicInteger calls = new AtomicInteger();
        handler.behaviour = e -> {
            if (calls.incrementAndGet() == 1) throw OutboxException.retryable("PROVIDER_TIMEOUT", "timed out talking to the provider");
        };
        processor.drain();
        assertThat(status(id)).isEqualTo("RETRY");
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE id = ?", String.class, id)).isEqualTo("PROVIDER_TIMEOUT");
        assertThat(processor.drain()).as("not due yet: backoff has not elapsed").isZero();
        clock.advance(Duration.ofHours(1));
        assertThat(processor.drain()).isEqualTo(1);
        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(attempts(id)).isEqualTo(2);
    }

    @Test
    void permanentFailureGoesStraightToTheDeadLetterAndCanBeReplayed() {
        UUID id = enqueue("perm-" + UUID.randomUUID());
        handler.behaviour = e -> { throw OutboxException.permanent("REJECTED", "provider refused: card secret 4111111111111111"); };
        processor.drain();
        assertThat(status(id)).isEqualTo("DEAD_LETTER");
        assertThat(attempts(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT last_error_detail FROM outbox_events WHERE id = ?", String.class, id)).as("error text is stored redacted").doesNotContain("4111111111111111");

        handler.behaviour = e -> { };                                    // the cause was fixed
        assertThat(store.replay(id, clock.instant())).isTrue();
        assertThat(status(id)).isEqualTo("PENDING");
        processor.drain();
        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(store.replay(id, clock.instant())).as("only dead letters can be replayed").isFalse();
    }

    @Test
    void exhaustingTheAttemptBudgetDeadLetters() {
        UUID id = enqueue("exhaust-" + UUID.randomUUID());
        int max = props.outbox().policyFor("RECONCILIATION_RUN").maxAttempts();
        handler.behaviour = e -> { throw new IllegalStateException("always broken"); };
        for (int i = 0; i < max + 2 && !"DEAD_LETTER".equals(status(id)); i++) {
            processor.drain();
            clock.advance(Duration.ofHours(1));                          // beyond the longest backoff
        }
        assertThat(status(id)).isEqualTo("DEAD_LETTER");
        assertThat(attempts(id)).isEqualTo(max);
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE id = ?", String.class, id)).startsWith("UNEXPECTED_");
    }

    @Test
    void aPoisonEventDoesNotBlockTheOthers() {
        UUID poison = enqueue("poison-" + UUID.randomUUID());
        List<UUID> good = new ArrayList<>();
        for (int i = 0; i < 5; i++) good.add(enqueue("good-" + i + "-" + UUID.randomUUID()));
        handler.behaviour = e -> { if (e.id().equals(poison)) throw OutboxException.permanent("POISON", "bad event"); };
        processor.drain();
        assertThat(status(poison)).isEqualTo("DEAD_LETTER");
        good.forEach(g -> assertThat(status(g)).isEqualTo("COMPLETED"));
    }

    @Test
    void anAbandonedClaimIsRecoveredAfterTheLeaseAndTheLateWorkerCannotOverwriteIt() {
        UUID id = enqueue("lease-" + UUID.randomUUID());
        var first = processor.claim(10);                                 // worker A claims, then "dies" or stalls
        assertThat(first).hasSize(1);
        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(processor.claim(10)).as("still leased: nobody else may take it").isEmpty();

        clock.advance(props.outbox().lease().plusSeconds(5));
        var second = processor.claim(10);                                // worker B takes over after the lease expired
        assertThat(second).hasSize(1);
        assertThat(second.get(0).recoveredFromExpiredLease()).isTrue();
        assertThat(second.get(0).event().attempts()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE id = ?", String.class, id)).isEqualTo("LEASE_EXPIRED");

        assertThat(store.complete(first.get(0).event(), clock.instant())).as("worker A woke up late: its result is fenced out").isFalse();
        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(store.complete(second.get(0).event(), clock.instant())).isTrue();
        assertThat(status(id)).isEqualTo("COMPLETED");
    }

    @Test
    void anEventFromANewerSchemaIsParkedNotMisread() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO outbox_events (id, event_type, aggregate_type, aggregate_id, payload, schema_version, dedupe_key, available_at) VALUES (?, 'RECONCILIATION_RUN', 'Test', 'x', '{}'::jsonb, 99, ?, ?)",
                id, "future-" + id, java.sql.Timestamp.from(clock.instant()));
        processor.drain();
        assertThat(status(id)).isEqualTo("DEAD_LETTER");
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE id = ?", String.class, id)).isEqualTo("UNSUPPORTED_SCHEMA");
        assertThat(handler.seen).doesNotContain(id);
    }

    @Test
    void concurrentWorkersNeverReceiveTheSameEvent() throws Exception {
        int events = 200, workers = 8;
        for (int i = 0; i < events; i++) enqueue("conc-" + i + "-" + UUID.randomUUID());
        Set<UUID> claimed = ConcurrentHashMap.newKeySet();
        AtomicInteger duplicates = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch go = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            String name = "w" + w;
            fs.add(pool.submit(() -> {
                go.await();
                while (true) {
                    var batch = store.claim(name, 7, clock.instant(), Duration.ofMinutes(5));
                    if (batch.isEmpty()) return null;
                    batch.forEach(c -> { if (!claimed.add(c.event().id())) duplicates.incrementAndGet(); });
                }
            }));
        }
        go.countDown();
        for (var f : fs) f.get();
        pool.shutdown();
        assertThat(duplicates.get()).isZero();
        assertThat(claimed).hasSize(events);
        assertThat(jdbc.queryForObject("SELECT max(attempts) FROM outbox_events", Integer.class)).isEqualTo(1);
    }
}
