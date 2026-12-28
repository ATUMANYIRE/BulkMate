package com.bulkmate.outbox;

/**
 * Performs the side effect for one event type. Contract:
 * <ul>
 *   <li>Idempotent: the same event may be delivered more than once (crash after the effect, before COMPLETED).</li>
 *   <li>Called with NO transaction open. External calls happen here; each state change is its own short transaction.</li>
 *   <li>Throws {@link OutboxException} to choose retry vs dead-letter; any other exception is retried.</li>
 * </ul>
 */
public interface OutboxHandler {
    OutboxEventType type();

    void handle(OutboxEvent event) throws Exception;
}
