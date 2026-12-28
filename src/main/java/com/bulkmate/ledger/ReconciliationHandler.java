package com.bulkmate.ledger;

import com.bulkmate.outbox.OutboxEvent;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxHandler;
import com.bulkmate.payments.PaymentReconciliationService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Scheduled reconciliation as a durable task: queue stale payment checks, then run the internal ledger checks. */
@Component
@RequiredArgsConstructor
class ReconciliationHandler implements OutboxHandler {
    private final PaymentReconciliationService payments;
    private final LedgerReconciliationService ledger;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.RECONCILIATION_RUN;
    }

    @Override
    public void handle(OutboxEvent e) {
        payments.scheduleVerifications();
        ledger.run();
    }
}
