package com.bulkmate.payments;

import com.bulkmate.outbox.OutboxEvent;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxHandler;
import com.bulkmate.outbox.OutboxPayloads.PaymentVerify;
import com.bulkmate.outbox.OutboxService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Polls the provider for one intent whose callback is late or missing. */
@Component
@RequiredArgsConstructor
class PaymentVerifyHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final PaymentReconciliationService reconciliation;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.PAYMENT_VERIFY;
    }

    @Override
    public void handle(OutboxEvent e) {
        reconciliation.verifyIntent(outbox.read(e, PaymentVerify.class).intentId());
    }
}
