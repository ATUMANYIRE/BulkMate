package com.bulkmate.payments;

/** What an adapter throws. {@code retryable}: timeout, 5xx, rate limit, DNS failure. Otherwise the provider refused the request. */
public class PaymentProviderException extends RuntimeException {
    private final boolean retryable;
    private final String code;

    public PaymentProviderException(boolean retryable, String code, String message) {
        super(message);
        this.retryable = retryable;
        this.code = code;
    }

    public PaymentProviderException(boolean retryable, String code, String message, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
        this.code = code;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public String code() {
        return code;
    }
}
