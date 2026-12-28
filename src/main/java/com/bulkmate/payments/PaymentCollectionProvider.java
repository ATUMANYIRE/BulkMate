package com.bulkmate.payments;

/** Asks a provider to collect money from a payer. Never means the money was collected: only a verified terminal result does. */
public interface PaymentCollectionProvider {
    /** Idempotent on {@code request.merchantReference()}: repeating the call must not create a second collection request. */
    PaymentProvider.Session createPayment(PaymentProvider.CollectionRequest request);
}
