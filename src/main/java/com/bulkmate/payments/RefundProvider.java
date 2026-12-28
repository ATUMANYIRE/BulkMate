package com.bulkmate.payments;

import java.math.BigDecimal;

public interface RefundProvider {
    /** Idempotent on {@code idempotencyKey}. */
    PaymentProvider.RefundOutcome refund(String idempotencyKey, String providerTransactionId, BigDecimal amount, String currency);
}
