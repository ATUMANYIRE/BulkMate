package com.bulkmate.payments;

import com.bulkmate.administration.FraudService;
import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.common.events.InternalEvents;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.ledger.DiscrepancyService;
import com.bulkmate.ledger.LedgerService;
import com.bulkmate.payments.PaymentProvider.EventType;
import com.bulkmate.payments.PaymentProvider.ProviderEvent;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.PaymentRepositories.PaymentTransactionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only place payment state changes in response to a provider. Handles webhooks and reconciliation identically: authenticated by the
 * provider adapter before anything is read, deduplicated by (provider, event id), group locked before payment rows, and money never
 * trusted without checking amount, currency and our own merchant reference. A capture we refuse is still recorded (REJECTED) and posted
 * to the ledger, because the money did arrive; the refund then reverses it through the normal asynchronous refund path.
 */
@Service
@RequiredArgsConstructor
public class PaymentWebhookService {
    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    private final PaymentProviders providers;
    private final PaymentIntentRepository intents;
    private final PaymentTransactionRepository transactions;
    private final BuyingGroupRepository groups;
    private final CommitmentRepository commitments;
    private final RefundService refunds;
    private final FraudService fraud;
    private final PaymentStateService states;
    private final PaymentAttempts attempts;
    private final LedgerService ledger;
    private final DiscrepancyService discrepancies;
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;
    private final com.bulkmate.common.config.BulkMateProperties props;
    private final com.bulkmate.common.metrics.BusinessMetrics metrics;
    private final Clock clock;

    public record Result(String eventId, String outcome) {}

    /** Entry point for HTTP webhooks. A bad signature changes nothing and is reported as 400. */
    @Transactional
    public Result handle(String providerCode, byte[] raw, Map<String, String> headers) {
        PaymentProvider provider;
        try {
            provider = providers.byCode(providerCode);
        } catch (ApiException e) {
            throw ApiException.notFound("Webhook endpoint");
        }
        ProviderEvent ev;
        try {
            ev = provider.parseWebhook(raw, headers);
        } catch (PaymentProvider.InvalidWebhookException e) {
            log.warn("Rejected webhook for {}: {}", providerCode, e.getMessage());
            metrics.webhook(provider.code(), "invalid_signature", 0);
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK", "Webhook signature or body is invalid");
        }
        long started = System.nanoTime();
        Result r = apply(provider, ev);
        metrics.webhook(provider.code(), r.outcome().toLowerCase(), System.nanoTime() - started);
        return r;
    }

    @Transactional
    public Result apply(PaymentProvider provider, ProviderEvent ev) {
        int fresh = jdbc.update("INSERT INTO payment_webhook_events (id, provider_code, event_id, event_type) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
                UUID.randomUUID(), provider.code(), ev.eventId(), ev.type().name());
        if (fresh == 0) return new Result(ev.eventId(), "DUPLICATE");
        String outcome = switch (ev.type()) {
            case PAYMENT_SUCCEEDED -> onSucceeded(provider, ev);
            case PAYMENT_FAILED -> onFailed(provider, ev);
            case REFUND_SUCCEEDED, IGNORED -> "IGNORED";
        };
        jdbc.update("UPDATE payment_webhook_events SET outcome = ? WHERE provider_code = ? AND event_id = ?", outcome, provider.code(), ev.eventId());
        return new Result(ev.eventId(), outcome);
    }

    /** Finds the intent by the provider's reference, an older attempt's reference, or the merchant reference we sent. */
    private PaymentIntent find(ProviderEvent ev) {
        PaymentIntent i = ev.reference() == null ? null : intents.findByProviderReference(ev.reference()).orElse(null);
        if (i == null) {
            UUID id = attempts.intentFor(ev.reference()).or(() -> attempts.intentFor(ev.merchantReference())).orElse(null);
            if (id != null) i = intents.findById(id).orElse(null);
        }
        return i;
    }

    private String onSucceeded(PaymentProvider provider, ProviderEvent ev) {
        PaymentIntent peek = find(ev);
        if (peek == null) {
            discrepancies.open(DiscrepancyService.Finding.of("UNMATCHED_PROVIDER_EVENT", "HIGH", "unmatched:" + provider.code() + ":" + ev.eventId(),
                    "A verified payment-succeeded callback matches none of our payment requests").amounts(null, ev.amount(), ev.currency()));
            return "UNKNOWN_REFERENCE";
        }
        BuyingGroup group = groups.lockById(peek.getGroupId()).orElseThrow();      // lock order: group first
        PaymentIntent intent = intents.lockById(peek.getId()).orElseThrow();
        Commitment commitment = commitments.findById(intent.getCommitmentId()).orElseThrow();
        Instant now = Instant.now(clock);
        String txId = ev.transactionId() != null ? ev.transactionId() : "tx_" + ev.eventId();
        if (transactions.existsByProviderCodeAndProviderTransactionId(provider.code(), txId)) return "DUPLICATE_TRANSACTION";

        PaymentTransaction tx = new PaymentTransaction();
        tx.setIntentId(intent.getId());
        tx.setProviderCode(provider.code());
        tx.setProviderTransactionId(txId);
        tx.setAmount(ev.amount() != null ? ev.amount() : intent.getAmount());
        tx.setCurrency(ev.currency() != null ? ev.currency() : intent.getCurrency());
        tx.setStatus("SUCCEEDED");
        tx.setSimulated(provider.simulated());
        if (tx.getAmount().signum() <= 0) return "INVALID_AMOUNT";
        tx = transactions.saveAndFlush(tx);
        String source = "webhook:" + provider.code() + ":" + ev.eventId();
        ledger.postReceipt(tx, intent, source);                                    // the provider captured it, so the books say so, whatever we decide next

        if (ev.merchantReference() != null && !ev.merchantReference().startsWith(intent.getIdempotencyKey())) {
            fraud.flag(intent.getUserId(), group.getId(), intent.getId(), "A payment callback carried a merchant reference that is not ours for this payment", "HIGH");
            tx.setStatus("REJECTED");
            refunds.refundTransaction(intent, tx, null, "WRONG_REFERENCE", "ref:" + tx.getId());
            return "MERCHANT_REFERENCE_MISMATCH_REFUNDED";
        }
        boolean mismatch = tx.getAmount().compareTo(intent.getAmount()) != 0 || !tx.getCurrency().equals(intent.getCurrency());
        if (mismatch) {
            fraud.flag(intent.getUserId(), group.getId(), intent.getId(), "Paid " + tx.getAmount() + " " + tx.getCurrency() + " but " + intent.getAmount() + " " + intent.getCurrency() + " was requested", "HIGH");
            tx.setStatus("REJECTED");   // money we received but will not keep: never the intent's paying transaction
            refunds.refundTransaction(intent, tx, null, "AMOUNT_MISMATCH", "mismatch:" + tx.getId());
            return "AMOUNT_MISMATCH_REFUNDED";
        }
        if (intent.getStatus().isPaid()) {
            tx.setStatus("REJECTED");
            refunds.refundTransaction(intent, tx, null, "DUPLICATE_PAYMENT", "dup:" + tx.getId());
            return "DUPLICATE_PAYMENT_REFUNDED";
        }
        boolean payable = intent.getStatus().acceptsPayment() && now.isBefore(intent.getExpiresAt().plus(props.payments().recovery().gracePeriod()))   // in-flight payments still count during the grace period
                && group.getStatus() == GroupStatus.PAYMENT_PENDING && commitment.getStatus() == Commitment.Status.PAYMENT_PENDING;
        if (!payable) {
            tx.setStatus("REJECTED");
            refunds.refundTransaction(intent, tx, null, "LATE_PAYMENT", "late:" + tx.getId());
            if (intent.getStatus().acceptsPayment()) states.transition(intent, PaymentIntent.Status.EXPIRED, "LATE_PAYMENT");
            return "LATE_PAYMENT_REFUNDED";
        }
        states.transition(intent, PaymentIntent.Status.SUCCEEDED, "PROVIDER_SUCCESS");
        intent.setPaidAt(now);
        attempts.finished(intent.getId(), ev.reference() != null ? ev.reference() : ev.merchantReference(), "SUCCEEDED", null);
        commitment.setStatus(Commitment.Status.PAID);
        events.publishEvent(new DomainEvents.PaymentConfirmed(intent.getId(), intent.getUserId(), group.getId()));
        events.publishEvent(new InternalEvents.PaymentSettled(group.getId()));
        return "PAID";
    }

    private String onFailed(PaymentProvider provider, ProviderEvent ev) {
        PaymentIntent peek = find(ev);
        if (peek == null) return "UNKNOWN_REFERENCE";
        groups.lockById(peek.getGroupId());
        PaymentIntent intent = intents.lockById(peek.getId()).orElseThrow();
        // Out-of-order protection: a failure can only ever fail something that is still waiting. It can never undo a payment.
        if (!intent.getStatus().acceptsPayment()) return "IGNORED_NOT_PAYABLE";
        PaymentTransaction tx = new PaymentTransaction();
        tx.setIntentId(intent.getId());
        tx.setProviderCode(intent.getProviderCode());
        tx.setProviderTransactionId(ev.transactionId() != null ? ev.transactionId() : "fail_" + ev.eventId());
        tx.setAmount(intent.getAmount());
        tx.setCurrency(intent.getCurrency());
        tx.setStatus("FAILED");
        tx.setFailureCode(ev.failureCode());
        tx.setFailureMessage("Payment attempt was declined");
        tx.setSimulated(intent.isSimulated());
        transactions.save(tx);
        intent.setFailureCount(intent.getFailureCount() + 1);
        intent.setLastFailureCode(ev.failureCode());
        attempts.finished(intent.getId(), ev.reference() != null ? ev.reference() : ev.merchantReference(), "FAILED", ev.failureCode());
        // Card-style sessions can be tried again as they are; a single-use request is over and needs a new attempt the participant starts.
        if (!providers.byCode(intent.getProviderCode()).retryOnSameSession()) states.transition(intent, PaymentIntent.Status.FAILED, "PROVIDER_FAILURE");
        events.publishEvent(new DomainEvents.PaymentFailed(intent.getId(), intent.getUserId(), intent.getGroupId(), ev.failureCode()));
        return "PAYMENT_FAILED_RETRYABLE";
    }
}
