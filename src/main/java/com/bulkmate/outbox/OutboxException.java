package com.bulkmate.outbox;

/** How a handler tells the worker what to do next. Anything else a handler throws is treated as retryable. */
public class OutboxException extends RuntimeException {
    private final boolean retryable;
    private final String code;

    private OutboxException(boolean retryable, String code, String message, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
        this.code = code;
    }

    /** Temporary condition (timeout, 5xx, rate limit, DNS): try again with backoff. */
    public static OutboxException retryable(String code, String message) {
        return new OutboxException(true, code, message, null);
    }

    public static OutboxException retryable(String code, String message, Throwable cause) {
        return new OutboxException(true, code, message, cause);
    }

    /** The event can never succeed (bad schema, rejected request): dead-letter it immediately for a human to look at. */
    public static OutboxException permanent(String code, String message) {
        return new OutboxException(false, code, message, null);
    }

    public boolean isRetryable() {
        return retryable;
    }

    public String code() {
        return code;
    }
}
