package com.bulkmate.outbox;

import java.util.UUID;

/** Version-1 event schemas. Adding a field is backward compatible; renaming/removing one requires a new schema version and a handler for both. */
public final class OutboxPayloads {
    private OutboxPayloads() {}

    /**
     * Ask the provider to start collecting {@code intentId}. {@code attempt} distinguishes a participant's explicit retry from the first
     * try. The payer's phone number lives on the intent, not here, so it is never copied into the outbox.
     */
    public record PaymentInitiate(UUID intentId, int attempt) {}

    /** Ask the provider for the authoritative state of an intent whose callback is late or missing. */
    public record PaymentVerify(UUID intentId) {}

    public record RefundInitiate(UUID refundId) {}

    public record SupplierQuoteRequest(UUID groupId, UUID supplierId, UUID requestedBy) {}

    public record PurchaseOrderSubmit(UUID purchaseOrderId) {}

    /** A supplier-reported change to a purchase order (from an API integration or an admin entering it). */
    public record SupplierStatusUpdate(UUID purchaseOrderId, String status, String supplierReference) {}

    /** The notification row is the source of truth for the message; the recipient's address is read at send time. */
    public record EmailSend(UUID notificationId) {}

    /**
     * A domain fact that must reach users. {@code kind} selects the (allow-listed) DomainEvents record that {@code eventJson} is read as;
     * the event is kept as JSON text so decimal amounts survive exactly. {@code eventKey} is unique per occurrence and makes redelivery idempotent.
     */
    public record NotificationDeliver(String kind, String eventKey, String eventJson) {}

    public record OrderTrackingUpdate(UUID orderId, String update) {}

    public record ReconciliationRun(String scope, String bucket) {}
}
