package com.bulkmate.payments;

import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.Money;
import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.common.events.InternalEvents;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.ledger.DiscrepancyService;
import com.bulkmate.ledger.LedgerService;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxPayloads.RefundInitiate;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.PaymentRepositories.PaymentTransactionRepository;
import com.bulkmate.payments.PaymentRepositories.RefundRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Requesting a refund records it as PENDING and commits a REFUND_INITIATE outbox event in the same transaction; the worker later asks the
 * provider (no transaction held) and {@link #complete} records the outcome. Capacity counts pending and succeeded refunds, so refunds can
 * never exceed what the transaction captured, and the same key never refunds twice. Callers hold the group lock (group, then payment rows).
 */
@Service
@RequiredArgsConstructor
public class RefundService {
    private final RefundRepository refunds;
    private final PaymentTransactionRepository transactions;
    private final PaymentIntentRepository intents;
    private final CommitmentRepository commitments;
    private final BuyingGroupRepository groups;
    private final PaymentStateService states;
    private final OutboxService outbox;
    private final LedgerService ledger;
    private final DiscrepancyService discrepancies;
    private final ApplicationEventPublisher events;
    private final com.bulkmate.common.metrics.BusinessMetrics metrics;
    private final Clock clock;

    /** Refunds {@code amount} (null = everything not yet refunded) of the intent's paying transaction. Returns the existing refund on a repeat call. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Refund refund(PaymentIntent intent, BigDecimal amount, String reason, String key) {
        PaymentTransaction tx = transactions.findFirstByIntentIdAndStatusOrderByCreatedAtAsc(intent.getId(), "SUCCEEDED")
                .orElseThrow(() -> ApiException.conflict("NOTHING_TO_REFUND", "No successful payment exists for this intent"));
        return refundTransaction(intent, tx, amount, reason, key);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Refund refundTransaction(PaymentIntent intent, PaymentTransaction tx, BigDecimal amount, String reason, String key) {
        String idem = "refund:" + intent.getId() + ":" + key;
        Optional<Refund> existing = refunds.findByIdempotencyKey(idem);
        if (existing.isPresent()) return existing.get();
        BigDecimal remaining = tx.getAmount().subtract(refunds.activeRefunded(tx.getId()));
        BigDecimal want = amount == null ? remaining : Money.round(amount, tx.getCurrency());
        if (want.signum() <= 0) throw ApiException.conflict("NOTHING_TO_REFUND", "Nothing is left to refund on this payment");
        if (want.compareTo(remaining) > 0) throw ApiException.conflict("REFUND_EXCEEDS_PAID", "Refund of " + want + " exceeds the refundable " + remaining);

        Refund r = new Refund();
        r.setTransactionId(tx.getId());
        r.setIntentId(intent.getId());
        r.setAmount(want);
        r.setCurrency(tx.getCurrency());
        r.setReason(reason);
        r.setStatus("PENDING");
        r.setIdempotencyKey(idem);
        r.setSimulated(tx.isSimulated());
        r = refunds.saveAndFlush(r);
        outbox.enqueue(OutboxEventType.REFUND_INITIATE, "Refund", r.getId(), new RefundInitiate(r.getId()), "refund.init:" + r.getId());
        recompute(intent, tx);
        return r;
    }

    /** A refund the provider definitively refused goes back in the queue (an administrator's decision). Same provider idempotency key. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Refund retry(Refund r, PaymentIntent intent) {
        if (!"FAILED".equals(r.getStatus())) throw ApiException.conflict("REFUND_NOT_FAILED", "Only failed refunds can be retried");
        PaymentTransaction tx = transactions.findById(r.getTransactionId()).orElseThrow();
        r.setStatus("PENDING");
        r.setFailureMessage(null);
        refunds.saveAndFlush(r);
        outbox.enqueue(OutboxEventType.REFUND_INITIATE, "Refund", r.getId(), new RefundInitiate(r.getId()), "refund.retry:" + r.getId() + ":" + Instant.now(clock).toEpochMilli() / 60_000);
        recompute(intent, tx);
        return r;
    }

    // ---- worker side ----------------------------------------------------------------------------------------------------

    public record Prepared(UUID refundId, UUID groupId, String providerCode, String idempotencyKey, String providerTransactionId, BigDecimal amount, String currency) {}

    /** What the worker needs to call the provider, or empty when there is nothing to do (already completed or no longer pending). */
    @Transactional(readOnly = true)
    public Optional<Prepared> prepare(UUID refundId) {
        Refund r = refunds.findById(refundId).orElse(null);
        if (r == null || !"PENDING".equals(r.getStatus())) return Optional.empty();
        PaymentTransaction tx = transactions.findById(r.getTransactionId()).orElseThrow();
        PaymentIntent i = intents.findById(r.getIntentId()).orElseThrow();
        return Optional.of(new Prepared(r.getId(), i.getGroupId(), tx.getProviderCode(), r.getIdempotencyKey(), tx.getProviderTransactionId(), r.getAmount(), r.getCurrency()));
    }

    /** Records the provider's answer. Idempotent: a refund that is no longer PENDING is left alone. Lock order: group, then payment rows. */
    @Transactional
    public void complete(UUID refundId, PaymentProvider.RefundOutcome out) {
        UUID groupId = intents.findById(refunds.findById(refundId).orElseThrow().getIntentId()).orElseThrow().getGroupId();
        groups.lockById(groupId).orElseThrow();
        Refund r = refunds.lockById(refundId).orElseThrow();
        if (!"PENDING".equals(r.getStatus())) return;
        PaymentTransaction tx = transactions.findById(r.getTransactionId()).orElseThrow();
        PaymentIntent intent = intents.lockById(r.getIntentId()).orElseThrow();
        if (out.succeeded()) {
            r.setStatus("SUCCEEDED");
            r.setProviderRefundId(out.refundId());
            r.setCompletedAt(Instant.now(clock));
            refunds.saveAndFlush(r);
            ledger.postRefund(r, tx, intent, "refund:" + r.getId());
            recompute(intent, tx);
            metrics.refundFinished(true, r.getCreatedAt(), Instant.now(clock));
            events.publishEvent(new DomainEvents.RefundIssued(intent.getUserId(), intent.getId(), r.getAmount(), r.getCurrency(), r.getReason()));
        } else {
            r.setStatus("FAILED");
            r.setFailureMessage(out.failureMessage() == null ? "Provider refused the refund" : out.failureMessage().substring(0, Math.min(300, out.failureMessage().length())));
            refunds.saveAndFlush(r);
            discrepancies.open(DiscrepancyService.Finding.of("REFUND_FAILED", "HIGH", "refund-failed:" + r.getId(), "The provider refused a refund owed to a participant")
                    .forIntent(intent.getId(), intent.getGroupId(), tx.getProviderCode(), tx.getProviderTransactionId()).forTransaction(tx.getId(), r.getId())
                    .amounts(r.getAmount(), null, r.getCurrency()));
            recompute(intent, tx);
            metrics.refundFinished(false, r.getCreatedAt(), Instant.now(clock));
        }
    }

    /**
     * Derives the intent's refund state from its refunds: fully refunded, a full refund in flight, partly refunded, or untouched.
     * Only the transaction that actually paid the intent counts; refunds of rejected captures do not change the intent.
     */
    private void recompute(PaymentIntent intent, PaymentTransaction tx) {
        if (!"SUCCEEDED".equals(tx.getStatus()) || !intent.getStatus().isPaid()) return;
        BigDecimal done = refunds.sumByStatus(tx.getId(), "SUCCEEDED");
        BigDecimal pending = refunds.sumByStatus(tx.getId(), "PENDING");
        PaymentIntent.Status next;
        if (done.compareTo(tx.getAmount()) >= 0) next = PaymentIntent.Status.REFUNDED;
        else if (pending.signum() > 0 && done.add(pending).compareTo(tx.getAmount()) >= 0) next = PaymentIntent.Status.REFUND_PENDING;
        else if (done.signum() > 0) next = PaymentIntent.Status.PARTIALLY_REFUNDED;
        else next = PaymentIntent.Status.SUCCEEDED;
        if (states.transition(intent, next, "REFUND_" + (next == PaymentIntent.Status.REFUNDED ? "COMPLETED" : "UPDATED")) && next == PaymentIntent.Status.REFUNDED) {
            commitments.findById(intent.getCommitmentId()).ifPresent(c -> c.setStatus(Commitment.Status.REFUNDED));
            events.publishEvent(new InternalEvents.IntentRefunded(intent.getGroupId(), intent.getCommitmentId()));
        }
    }
}
