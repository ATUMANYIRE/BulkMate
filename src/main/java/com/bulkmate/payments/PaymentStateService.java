package com.bulkmate.payments;

import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The only code that changes a payment intent's status: validates the move and appends it to payment_status_history in the same transaction. */
@Service
@RequiredArgsConstructor
public class PaymentStateService {
    private final JdbcTemplate jdbc;
    private final com.bulkmate.common.metrics.BusinessMetrics metrics;
    private final java.time.Clock clock;

    /** @return true if the status changed (same-status calls are no-ops and leave no history). */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean transition(PaymentIntent intent, PaymentIntent.Status next, String reason) {
        return transition(intent, next, reason, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean transition(PaymentIntent intent, PaymentIntent.Status next, String reason, UUID actor) {
        PaymentIntent.Status from = intent.getStatus();
        if (from == next) return false;
        intent.moveTo(next);
        jdbc.update("INSERT INTO payment_status_history (id, intent_id, from_status, to_status, reason, actor_id, correlation_id) VALUES (?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), intent.getId(), from.name(), next.name(), reason, actor, MDC.get("requestId"));
        metrics.paymentTransition(from, next, intent.getCreatedAt(), java.time.Instant.now(clock));
        return true;
    }

    /** Records the creation of an intent (no previous status). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void created(PaymentIntent intent, String reason) {
        jdbc.update("INSERT INTO payment_status_history (id, intent_id, from_status, to_status, reason, correlation_id) VALUES (?, ?, NULL, ?, ?, ?)",
                UUID.randomUUID(), intent.getId(), intent.getStatus().name(), reason, MDC.get("requestId"));
    }
}
