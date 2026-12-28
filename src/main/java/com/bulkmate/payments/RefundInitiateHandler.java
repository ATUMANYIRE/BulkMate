package com.bulkmate.payments;

import com.bulkmate.outbox.OutboxEvent;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxException;
import com.bulkmate.outbox.OutboxHandler;
import com.bulkmate.outbox.OutboxPayloads.RefundInitiate;
import com.bulkmate.outbox.OutboxService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Sends a pending refund to the provider (idempotent on the refund's key) with no transaction held, then records the outcome. */
@Component
@RequiredArgsConstructor
class RefundInitiateHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final RefundService refunds;
    private final PaymentProviders providers;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.REFUND_INITIATE;
    }

    @Override
    public void handle(OutboxEvent e) {
        RefundInitiate p = outbox.read(e, RefundInitiate.class);
        var prepared = refunds.prepare(p.refundId());
        if (prepared.isEmpty()) return;                                      // completed by an earlier delivery
        var r = prepared.get();
        PaymentProvider.RefundOutcome out;
        try {
            out = providers.byCode(r.providerCode()).refund(r.idempotencyKey(), r.providerTransactionId(), r.amount(), r.currency());
        } catch (PaymentProviderException pe) {
            if (pe.isRetryable()) throw OutboxException.retryable(pe.code(), pe.getMessage(), pe);   // stays PENDING; the outbox retries with backoff
            out = new PaymentProvider.RefundOutcome(false, null, "Provider refused the refund (" + pe.code() + ")");
        }
        refunds.complete(r.refundId(), out);
    }
}
