package com.bulkmate.payments;

import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.outbox.OutboxEvent;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxException;
import com.bulkmate.outbox.OutboxHandler;
import com.bulkmate.outbox.OutboxPayloads.PaymentInitiate;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Asks the provider to start collecting. Shape: (1) a short transaction decides whether there is anything to do and records the attempt,
 * (2) the provider is called with no transaction and no lock held, (3) a second short transaction takes the group lock and records the
 * result. A crash between 2 and 3 only repeats the call, which is idempotent on the attempt's merchant reference.
 */
@Component
@RequiredArgsConstructor
class PaymentInitiateHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final PaymentIntentRepository intents;
    private final BuyingGroupRepository groups;
    private final PaymentProviders providers;
    private final PaymentAttempts attempts;
    private final PaymentStateService states;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.PAYMENT_INITIATE;
    }

    private record Plan(String providerCode, PaymentProvider.CollectionRequest request) {}

    @Override
    public void handle(OutboxEvent e) {
        PaymentInitiate p = outbox.read(e, PaymentInitiate.class);
        Plan plan = tx.execute(s -> plan(p));
        if (plan == null) return;                                           // nothing to do: already initiated, superseded, or the window closed
        PaymentProvider.Session session;
        try {
            session = providers.byCode(plan.providerCode()).createPayment(plan.request());
        } catch (PaymentProviderException pe) {
            if (pe.isRetryable()) throw OutboxException.retryable(pe.code(), pe.getMessage(), pe);
            tx.executeWithoutResult(s -> refused(p, pe.code()));
            return;
        }
        tx.executeWithoutResult(s -> accepted(p, session));
    }

    private Plan plan(PaymentInitiate p) {
        PaymentIntent i = intents.findById(p.intentId()).orElse(null);
        if (i == null || i.getAttempt() != p.attempt() || i.getStatus() != PaymentIntent.Status.CREATED) return null;
        BuyingGroup g = groups.findById(i.getGroupId()).orElseThrow();
        if (g.getStatus() != GroupStatus.PAYMENT_PENDING || !Instant.now(clock).isBefore(i.getExpiresAt())) return null;
        String merchantRef = PaymentAttempts.merchantReference(i, p.attempt());
        attempts.begin(i.getId(), p.attempt(), merchantRef);
        return new Plan(i.getProviderCode(), new PaymentProvider.CollectionRequest(merchantRef, i.getAmount(), i.getCurrency(), "BulkMate group purchase: " + g.getTitle(),
                i.getPayerMsisdn() == null ? null : new PaymentProvider.Payer(i.getPayerMsisdn(), i.getPayerNetwork())));
    }

    private void accepted(PaymentInitiate p, PaymentProvider.Session session) {
        UUID groupId = intents.findById(p.intentId()).orElseThrow().getGroupId();
        groups.lockById(groupId).orElseThrow();                              // lock order: group first
        PaymentIntent i = intents.lockById(p.intentId()).orElseThrow();
        attempts.accepted(i.getId(), p.attempt(), session.reference());
        if (i.getAttempt() != p.attempt()) return;
        i.setProviderReference(session.reference());
        i.setCheckoutUrl(session.checkoutUrl());
        i.setInitiatedAt(Instant.now(clock));
        if (i.getStatus() == PaymentIntent.Status.CREATED) states.transition(i, PaymentIntent.Status.PENDING, "PROVIDER_ACCEPTED");
        // else: a callback already moved it (the provider was faster than us); the reference is still worth keeping
    }

    private void refused(PaymentInitiate p, String code) {
        UUID groupId = intents.findById(p.intentId()).orElseThrow().getGroupId();
        groups.lockById(groupId).orElseThrow();
        PaymentIntent i = intents.lockById(p.intentId()).orElseThrow();
        attempts.failLatest(i.getId(), p.attempt(), code);
        if (i.getAttempt() != p.attempt() || i.getStatus() != PaymentIntent.Status.CREATED) return;
        i.setFailureCount(i.getFailureCount() + 1);
        i.setLastFailureCode(code);
        states.transition(i, PaymentIntent.Status.FAILED, "PROVIDER_REFUSED_REQUEST");
        events.publishEvent(new DomainEvents.PaymentFailed(i.getId(), i.getUserId(), i.getGroupId(), code));
    }
}
