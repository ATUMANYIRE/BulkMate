package com.bulkmate.payments;

import java.math.BigDecimal;

/** Paying money OUT (supplier payouts). Interface only: no adapter exists and nothing calls it yet. See docs/RWANDA_PAYMENTS.md. */
public interface PaymentDisbursementProvider {
    String code();

    record DisbursementOutcome(boolean accepted, String providerReference, String failureMessage) {}

    DisbursementOutcome disburse(String idempotencyKey, String msisdn, String network, BigDecimal amount, String currency, String reason);
}
