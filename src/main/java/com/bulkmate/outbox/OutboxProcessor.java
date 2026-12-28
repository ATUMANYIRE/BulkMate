package com.bulkmate.outbox;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.web.RedactingConverter;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Claims events and runs their handlers, then records the outcome. No transaction is open while a handler runs: claiming and
 * recording are single statements, and handlers open their own short transactions around state changes.
 * {@link #drain} runs everything that is due on the calling thread; the background {@link OutboxWorker} uses {@link #claim}/{@link #execute}.
 */
@Component
public class OutboxProcessor {
    private static final Logger log = LoggerFactory.getLogger(OutboxProcessor.class);
    private final OutboxStore store;
    private final Map<String, OutboxHandler> handlers = new HashMap<>();
    private final RetryPolicies retry;
    private final OutboxMetrics metrics;
    private final BulkMateProperties props;
    private final Clock clock;
    private final String instanceId = "w-" + ProcessHandle.current().pid() + "-" + UUID.randomUUID().toString().substring(0, 8);

    public OutboxProcessor(OutboxStore store, List<OutboxHandler> all, RetryPolicies retry, OutboxMetrics metrics, BulkMateProperties props, Clock clock) {
        this.store = store;
        this.retry = retry;
        this.metrics = metrics;
        this.props = props;
        this.clock = clock;
        for (OutboxHandler h : all) {
            if (handlers.put(h.type().name(), h) != null) throw new IllegalStateException("Two handlers for " + h.type());
        }
    }

    public String instanceId() {
        return instanceId;
    }

    public List<OutboxStore.Claimed> claim(int limit) {
        List<OutboxStore.Claimed> claimed = store.claim(instanceId, limit, Instant.now(clock), props.outbox().lease());
        claimed.stream().filter(OutboxStore.Claimed::recoveredFromExpiredLease).forEach(c -> metrics.leaseRecovered(c.event().type()));
        return claimed;
    }

    /** Runs one claimed event to an outcome. Never throws. */
    public void execute(OutboxEvent e) {
        String previous = MDC.get("requestId");
        MDC.put("requestId", e.correlationId() == null ? e.id().toString() : e.correlationId());
        MDC.put("outboxEventId", e.id().toString());
        var sample = metrics.start();
        String outcome = "success";
        try {
            outcome = run(e);
        } finally {
            metrics.stop(sample, e.type(), outcome);
            metrics.outcome(e.type(), outcome);
            MDC.remove("outboxEventId");
            if (previous == null) MDC.remove("requestId"); else MDC.put("requestId", previous);
        }
    }

    private String run(OutboxEvent e) {
        var policy = retry.policyFor(e.type());
        if (e.attempts() > policy.maxAttempts()) {      // e.g. the worker died on every attempt: the claim itself used up the budget
            return finish(store.deadLetter(e, "MAX_ATTEMPTS", "Attempt budget of " + policy.maxAttempts() + " used up"), "dead_letter", e);
        }
        OutboxHandler h = handlers.get(e.type());
        if (h == null) return finish(store.deadLetter(e, "NO_HANDLER", "No handler registered for " + e.type()), "dead_letter", e);
        OutboxEventType type = h.type();
        if (e.schemaVersion() > type.currentVersion()) {
            return finish(store.deadLetter(e, "UNSUPPORTED_SCHEMA", "Schema v" + e.schemaVersion() + " is newer than this build understands (v" + type.currentVersion() + ")"), "dead_letter", e);
        }
        try {
            h.handle(e);
            return finish(store.complete(e, Instant.now(clock)), "success", e);
        } catch (OutboxException oe) {
            return failed(e, oe.isRetryable(), oe.code(), oe.getMessage());
        } catch (ApiException ae) {
            return failed(e, false, "BUSINESS_RULE_" + ae.getCode(), ae.getMessage());     // a rule violation does not heal by waiting
        } catch (Throwable t) {
            boolean interrupted = Thread.interrupted();
            return failed(e, true, interrupted ? "INTERRUPTED_OR_TIMED_OUT" : "UNEXPECTED_" + t.getClass().getSimpleName(), t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private String failed(OutboxEvent e, boolean retryable, String code, String message) {
        String detail = RedactingConverter.redact(message);
        if (!retryable || retry.exhausted(e.type(), e.attempts())) {
            log.error("Outbox event {} ({}) dead-lettered after {} attempt(s): {}", e.id(), e.type(), e.attempts(), code);
            return finish(store.deadLetter(e, code, detail), "dead_letter", e);
        }
        Instant next = Instant.now(clock).plus(retry.delayAfter(e.type(), e.attempts()));
        log.warn("Outbox event {} ({}) attempt {} failed ({}); retrying at {}", e.id(), e.type(), e.attempts(), code, next);
        return finish(store.retryLater(e, next, code, detail), "retry", e);
    }

    private String finish(boolean recorded, String outcome, OutboxEvent e) {
        if (!recorded) {
            log.warn("Outbox event {} ({}): lease was lost to another worker before the outcome could be recorded", e.id(), e.type());
            return "lost_lease";
        }
        return outcome;
    }

    /** Runs everything currently due, on this thread, including events that handlers enqueue meanwhile. Returns how many ran. */
    public int drain(int max) {
        int ran = 0;
        while (ran < max) {
            List<OutboxStore.Claimed> batch = claim(Math.min(props.outbox().batchSize(), max - ran));
            if (batch.isEmpty()) break;
            for (var c : batch) {
                execute(c.event());
                ran++;
            }
        }
        return ran;
    }

    public int drain() {
        return drain(10_000);
    }
}
