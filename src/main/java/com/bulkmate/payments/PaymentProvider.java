package com.bulkmate.payments;

import java.math.BigDecimal;
import java.util.Set;

/**
 * Everything the platform needs from a payment processor, composed from the small interfaces below so an adapter can be reviewed one
 * capability at a time. Real processors (MTN MoMo, Airtel Money, an aggregator) implement this; only the simulated one ships today.
 * Adapters are called by outbox handlers with NO database transaction open; every method must honour the configured timeout and
 * signal trouble with {@link PaymentProviderException}.
 */
public interface PaymentProvider extends PaymentCollectionProvider, PaymentStatusProvider, RefundProvider, PaymentWebhookVerifier {
    String code();

    /** True when no real money can ever move through this provider. Surfaced on every intent, transaction and refund. */
    boolean simulated();

    /** Mobile-money style providers need the payer's number and network before a request can be made. */
    default boolean requiresPayerDetails() {
        return false;
    }

    /** Networks this provider can collect from (empty = not network specific). */
    default Set<String> supportedNetworks() {
        return Set.of();
    }

    /**
     * True when a failed attempt can simply be paid again on the same session (card-style). False when every request is single-use and a
     * retry needs a new attempt initiated by the participant (mobile-money style).
     */
    default boolean retryOnSameSession() {
        return false;
    }

    record Payer(String msisdn, String network) {}

    /** {@code merchantReference} is our unique reference for this attempt; providers echo it back so callbacks can be matched. */
    record CollectionRequest(String merchantReference, BigDecimal amount, String currency, String description, Payer payer) {}

    record Session(String reference, String checkoutUrl) {}

    record RefundOutcome(boolean succeeded, String refundId, String failureMessage) {}

    enum State { UNKNOWN, PENDING, PROCESSING, PAID, FAILED }

    /** Authoritative state at the provider. {@code UNKNOWN} means the provider has no record of the reference. */
    record Status(State state, String transactionId, BigDecimal amount, String currency, String failureCode) {
        public boolean paid() {
            return state == State.PAID;
        }

        public boolean failed() {
            return state == State.FAILED;
        }

        public boolean processing() {
            return state == State.PROCESSING;
        }

        public static Status unknown() {
            return new Status(State.UNKNOWN, null, null, null, null);
        }
    }

    enum EventType { PAYMENT_SUCCEEDED, PAYMENT_FAILED, REFUND_SUCCEEDED, IGNORED }

    /** A verified provider callback (or a status poll expressed as one). {@code merchantReference} is null when the provider does not echo it. */
    record ProviderEvent(String eventId, EventType type, String reference, String transactionId, BigDecimal amount,
                         String currency, String failureCode, String merchantReference) {
        public ProviderEvent(String eventId, EventType type, String reference, String transactionId, BigDecimal amount, String currency, String failureCode) {
            this(eventId, type, reference, transactionId, amount, currency, failureCode, null);
        }
    }

    class InvalidWebhookException extends RuntimeException {
        public InvalidWebhookException(String m) {
            super(m);
        }
    }
}
