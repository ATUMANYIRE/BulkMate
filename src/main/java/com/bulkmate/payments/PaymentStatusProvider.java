package com.bulkmate.payments;

/** Authoritative status lookup, used when a callback is late or missing. */
public interface PaymentStatusProvider {
    PaymentProvider.Status fetchStatus(String providerReference);
}
