package com.bulkmate.common.events;

import java.util.UUID;

/**
 * Synchronous, in-transaction signals between modules whose services must not depend on each other
 * (payments/orders -> groups). Plain {@code @EventListener}s run inside the publisher's transaction.
 */
public final class InternalEvents {
    private InternalEvents() {}

    /** A payment intent of this group changed state; the group may now be fully funded. */
    public record PaymentSettled(UUID groupId) {}

    /** An order of this group reached a terminal state; the group may now be complete. */
    public record OrderSettled(UUID groupId) {}

    /** The supplier confirmed a purchase (possibly of fewer units than ordered). */
    public record PurchaseRecorded(UUID groupId, UUID purchaseOrderId) {}

    /** A participant's payment was refunded in full (the provider confirmed): their order, if still open, is closed as refunded. */
    public record IntentRefunded(UUID groupId, UUID commitmentId) {}

    /** The supplier could not or would not fulfil the purchase order. */
    public record PurchaseFailed(UUID groupId, UUID purchaseOrderId, String reason) {}
}
