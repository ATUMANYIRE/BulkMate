package com.bulkmate.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.bulkmate.outbox.OutboxPayloads.ReconciliationRun;
import com.bulkmate.support.IntegrationTest;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PostgreSQL "interruption" on the local test database: every other connection to it is terminated server-side (what a failover or a
 * restart looks like to the application), repeatedly, while the real background worker is processing. The worker must come back by itself.
 */
@TestPropertySource(properties = {"bulkmate.outbox.worker-enabled=true", "bulkmate.outbox.poll-interval=100ms", "bulkmate.outbox.lease=3s", "bulkmate.outbox.handler-timeout=5s"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DatabaseOutageIT extends IntegrationTest {
    @Autowired OutboxService outbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired OutboxHealthIndicator health;

    private void killEveryOtherConnection() {
        try {
            jdbc.queryForList("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()");
        } catch (RuntimeException ignored) {
            // our own connection may be one of the victims of a previous round
        }
    }

    @Test
    void theWorkerSurvivesConnectionLossAndFinishesEveryEventOnce() throws Exception {
        jdbc.update("DELETE FROM outbox_events");
        for (int i = 0; i < 40; i++) {
            String key = "outage-" + i + "-" + UUID.randomUUID();
            tx.executeWithoutResult(s -> outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Test", UUID.randomUUID(), new ReconciliationRun("ALL", key), key));
        }
        for (int round = 0; round < 6; round++) {
            killEveryOtherConnection();
            Thread.sleep(150);
        }
        await().atMost(Duration.ofSeconds(60)).ignoreExceptions().untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'COMPLETED'", Long.class)).as("every event completed").isEqualTo(40));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'DEAD_LETTER'", Long.class)).as("an outage is not the event's fault").isZero();
        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().untilAsserted(() -> assertThat(health.health().getStatus().getCode()).isEqualTo("UP"));
    }
}
