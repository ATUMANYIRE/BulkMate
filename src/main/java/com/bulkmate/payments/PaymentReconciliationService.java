package com.bulkmate.payments;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.ledger.DiscrepancyService;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxException;
import com.bulkmate.outbox.OutboxPayloads.PaymentVerify;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.payments.PaymentProvider.EventType;
import com.bulkmate.payments.PaymentProvider.ProviderEvent;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Repairs missed callbacks by asking the provider about payment requests that stayed unpaid, and applying what it reports through the same
 * path a callback takes. Provider calls never happen inside a transaction. The scheduler enqueues one PAYMENT_VERIFY event per stale intent
 * (so each gets its own retries); {@link #reconcile()} is the same work done in one synchronous sweep, for administrators and tests.
 */
@Service
@RequiredArgsConstructor
public class PaymentReconciliationService {
    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliationService.class);
    private static final int PAGE = 200;
    private final PaymentIntentRepository intents;
    private final PaymentProviders providers;
    private final PaymentWebhookService webhook;
    private final PaymentStateService states;
    private final OutboxService outbox;
    private final DiscrepancyService discrepancies;
    private final TransactionTemplate tx;
    private final com.bulkmate.common.settings.PlatformSettingsService settings;
    private final BulkMateProperties props;
    private final Clock clock;

    public record Report(int checked, int settled, List<String> notes) {}

    private record Cursor(Instant ts, UUID id) {}

    private Instant cutoff() {
        return Instant.now(clock).minus(Duration.ofMinutes(settings.integer("payments.reconcile_after_minutes", 15)));
    }

    /** Synchronous sweep: verifies every stale unpaid intent now. */
    public Report reconcile() {
        int checked = 0, settled = 0;
        List<String> notes = new ArrayList<>();
        Cursor c = new Cursor(Instant.EPOCH, new UUID(0, 0));
        // Keyset paging: unpaid intents stay unpaid, so an offset (or a single page) would starve everything behind them.
        while (true) {
            Cursor at = c;
            List<PaymentIntent> stale = tx.execute(s -> intents.staleUnpaid(cutoff(), at.ts(), at.id(), PageRequest.of(0, PAGE)));
            if (stale == null || stale.isEmpty()) break;
            checked += stale.size();
            for (PaymentIntent i : stale) {
                try {
                    String outcome = verifyIntent(i.getId());
                    notes.add(i.getId() + " -> " + outcome);
                    if ("PAID".equals(outcome) || outcome.endsWith("_REFUNDED")) settled++;
                } catch (RuntimeException e) {
                    log.error("Reconciliation of intent {} failed: {}", i.getId(), e.getClass().getSimpleName());
                    notes.add(i.getId() + " -> ERROR");
                }
            }
            PaymentIntent last = stale.get(stale.size() - 1);
            c = new Cursor(last.getCreatedAt(), last.getId());
            if (stale.size() < PAGE) break;
        }
        return new Report(checked, settled, notes);
    }

    /** Scheduler entry: one PAYMENT_VERIFY outbox event per stale intent, at most one per intent per hour. */
    public int scheduleVerifications() {
        long bucket = Instant.now(clock).getEpochSecond() / 3600;
        int n = 0;
        Cursor c = new Cursor(Instant.EPOCH, new UUID(0, 0));
        while (true) {
            Cursor at = c;
            List<PaymentIntent> stale = tx.execute(s -> intents.staleUnpaid(cutoff(), at.ts(), at.id(), PageRequest.of(0, PAGE)));
            if (stale == null || stale.isEmpty()) break;
            for (PaymentIntent i : stale) {
                Boolean added = tx.execute(s -> outbox.enqueue(OutboxEventType.PAYMENT_VERIFY, "PaymentIntent", i.getId(), new PaymentVerify(i.getId()), "verify:" + i.getId() + ":" + bucket));
                if (Boolean.TRUE.equals(added)) n++;
            }
            PaymentIntent last = stale.get(stale.size() - 1);
            c = new Cursor(last.getCreatedAt(), last.getId());
            if (stale.size() < PAGE) break;
        }
        return n;
    }

    /**
     * Asks the provider about one intent (no transaction open) and applies the answer. Returns a short outcome label. A provider that cannot be
     * reached is a retryable failure for the outbox; it is never read as "not paid".
     */
    public String verifyIntent(UUID intentId) {
        PaymentIntent i = tx.execute(s -> intents.findById(intentId).orElse(null));
        if (i == null || i.getProviderReference() == null || !i.getStatus().isOutstanding()) return "SKIPPED";
        PaymentProvider p = providers.byCode(i.getProviderCode());
        PaymentProvider.Status st;
        try {
            st = p.fetchStatus(i.getProviderReference());
        } catch (PaymentProviderException e) {
            if (e.isRetryable()) throw OutboxException.retryable(e.code(), e.getMessage(), e);
            throw OutboxException.permanent(e.code(), e.getMessage());
        }
        switch (st.state()) {
            case PAID -> {
                var ev = new ProviderEvent("recon:" + i.getProviderReference(), EventType.PAYMENT_SUCCEEDED, i.getProviderReference(), st.transactionId(), st.amount(), st.currency(), null);
                return tx.execute(s -> webhook.apply(p, ev).outcome());
            }
            case FAILED -> {
                var ev = new ProviderEvent("recon-failed:" + i.getProviderReference() + ":" + i.getAttempt(), EventType.PAYMENT_FAILED, i.getProviderReference(), null, st.amount(), st.currency(), st.failureCode());
                return tx.execute(s -> webhook.apply(p, ev).outcome());
            }
            case PROCESSING -> {
                tx.executeWithoutResult(s -> intents.lockById(intentId).ifPresent(x -> {
                    if (x.getStatus() == PaymentIntent.Status.CREATED || x.getStatus() == PaymentIntent.Status.PENDING) states.transition(x, PaymentIntent.Status.PROCESSING, "PROVIDER_PROCESSING");
                }));
                return "PROCESSING";
            }
            default -> {
                return st.state().name();
            }
        }
    }
}
