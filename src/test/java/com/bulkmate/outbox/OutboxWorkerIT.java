package com.bulkmate.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.bulkmate.groups.GroupLifecycleService;
import com.bulkmate.groups.GroupScheduler;
import com.bulkmate.outbox.OutboxPayloads.ReconciliationRun;
import com.bulkmate.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The real background worker (everywhere else the outbox is drained by hand). The context is discarded afterwards so its polling threads
 * cannot pick up events that other test classes create.
 */
@TestPropertySource(properties = {"bulkmate.outbox.worker-enabled=true", "bulkmate.outbox.poll-interval=1s", "bulkmate.outbox.lease=3s", "bulkmate.outbox.handler-timeout=2s"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OutboxWorkerIT extends IntegrationTest {
    @Autowired OutboxService outbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired OutboxHealthIndicator health;
    @Autowired GroupLifecycleService lifecycle;
    @Autowired Clock clock;

    @Test
    void theWorkerProcessesCommittedEventsInTheBackground() {
        jdbc.update("DELETE FROM outbox_events");
        for (int i = 0; i < 5; i++) {
            String key = "bg-" + i + "-" + UUID.randomUUID();
            tx.executeWithoutResult(s -> outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", UUID.randomUUID(), new ReconciliationRun("ALL", key), key));
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'COMPLETED'", Long.class)).isEqualTo(5));
        assertThat(jdbc.queryForObject("SELECT max(attempts) FROM outbox_events", Integer.class)).as("each event ran exactly once").isEqualTo(1);
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void anEventLeftBehindByACrashedWorkerIsRecoveredWhenItsLeaseExpires() {
        jdbc.update("DELETE FROM outbox_events");
        UUID id = UUID.randomUUID();
        // what a worker that died mid-handler leaves in the table: PROCESSING with a lease that has already run out
        jdbc.update("INSERT INTO outbox_events (id, event_type, aggregate_type, aggregate_id, payload, schema_version, status, attempts, locked_by, lease_expires_at, last_attempt_at, dedupe_key, available_at) "
                + "VALUES (?, 'RECONCILIATION_RUN', 'Test', 'x', '{\"scope\":\"ALL\",\"bucket\":\"crash\"}'::jsonb, 1, 'PROCESSING', 1, 'dead-worker', ?, ?, ?, ?)",
                id, Timestamp.from(Instant.now().minusSeconds(60)), Timestamp.from(Instant.now().minusSeconds(120)), "crash-" + id, Timestamp.from(Instant.now().minusSeconds(120)));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, id)).isEqualTo("COMPLETED"));
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE id = ?", Integer.class, id)).isEqualTo(2);
    }

    @Test
    void aBacklogIsDrainedFasterThanConcurrencyPerPollInterval() {
        jdbc.update("DELETE FROM outbox_events");
        int n = 120;
        for (int i = 0; i < n; i++) {
            String key = "burst-" + i + "-" + UUID.randomUUID();
            tx.executeWithoutResult(s -> outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", UUID.randomUUID(), new ReconciliationRun("ALL", key), key));
        }
        // one claim per 1 s poll with 4 handler threads would take n / 4 = 30 s; claiming again straight away takes a few seconds
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'COMPLETED'", Long.class)).isEqualTo((long) n));
    }

    @Test
    void theSchedulersReconciliationTaskIsEnqueuedOncePerBucketAndRuns() {
        jdbc.update("DELETE FROM outbox_events");
        GroupScheduler scheduler = new GroupScheduler(lifecycle, outbox, tx, clock);
        scheduler.reconcile();
        scheduler.reconcile();                      // a second instance in the same five minutes
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.queryForList("SELECT status FROM outbox_events WHERE event_type = 'RECONCILIATION_RUN' AND dedupe_key LIKE 'reconcile:%'", String.class)).containsExactly("COMPLETED"));
    }
}
