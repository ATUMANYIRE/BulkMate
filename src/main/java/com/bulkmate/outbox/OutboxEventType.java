package com.bulkmate.outbox;

import com.bulkmate.outbox.OutboxPayloads.*;

/**
 * Every event type, with the explicit payload schema it carries and the schema version this build writes. Payloads hold identifiers and
 * small scalars only: handlers load current state, so a stale event can never overwrite newer data and no personal data is copied here.
 */
public enum OutboxEventType {
    PAYMENT_INITIATE(PaymentInitiate.class, 1),
    PAYMENT_VERIFY(PaymentVerify.class, 1),
    REFUND_INITIATE(RefundInitiate.class, 1),
    SUPPLIER_QUOTE_REQUEST(SupplierQuoteRequest.class, 1),
    PURCHASE_ORDER_SUBMIT(PurchaseOrderSubmit.class, 1),
    SUPPLIER_STATUS_UPDATE(SupplierStatusUpdate.class, 1),
    EMAIL_SEND(EmailSend.class, 1),
    NOTIFICATION_DELIVER(NotificationDeliver.class, 1),
    ORDER_TRACKING_UPDATE(OrderTrackingUpdate.class, 1),
    RECONCILIATION_RUN(ReconciliationRun.class, 1);

    private final Class<?> payload;
    private final int version;

    OutboxEventType(Class<?> payload, int version) {
        this.payload = payload;
        this.version = version;
    }

    public Class<?> payloadClass() {
        return payload;
    }

    /** The schema version written today. Handlers accept this version and older ones they still understand. */
    public int currentVersion() {
        return version;
    }
}
