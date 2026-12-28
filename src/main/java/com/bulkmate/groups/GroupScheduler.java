package com.bulkmate.groups;

import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxPayloads.ReconciliationRun;
import com.bulkmate.outbox.OutboxService;
import java.time.Clock;
import org.springframework.transaction.support.TransactionTemplate;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Time-driven transitions. Safe to run on several instances at once: every step re-checks state under the group row lock. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "bulkmate.scheduling", name = "enabled", havingValue = "true", matchIfMissing = true)
public class GroupScheduler {
    private static final Logger log = LoggerFactory.getLogger(GroupScheduler.class);
    /** The reconciliation task is about the whole platform, not one row; the outbox requires some aggregate id. */
    private static final java.util.UUID NO_AGGREGATE = new java.util.UUID(0, 0);
    private final GroupLifecycleService lifecycle;
    private final OutboxService outbox;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${bulkmate.scheduling.deadline-sweep-ms:30000}", initialDelayString = "${bulkmate.scheduling.initial-delay-ms:20000}")
    public void sweep() {
        var d = lifecycle.processDeadlines();
        var p = lifecycle.processPaymentDeadlines();
        if (d.changed() + p.changed() + d.errors() + p.errors() > 0) log.info("Sweep: deadlines {} payment-deadlines {}", d, p);
    }

    @Scheduled(fixedDelayString = "${bulkmate.scheduling.reconcile-ms:300000}", initialDelayString = "${bulkmate.scheduling.initial-delay-ms:20000}")
    public void reconcile() {
        // one task per five-minute bucket however many instances are running; the outbox runs it with retries
        String bucket = Long.toString(clock.instant().getEpochSecond() / 300);
        tx.executeWithoutResult(s -> outbox.enqueue(OutboxEventType.RECONCILIATION_RUN, "Reconciliation", NO_AGGREGATE, new ReconciliationRun("ALL", bucket), "reconcile:" + bucket));
    }
}
