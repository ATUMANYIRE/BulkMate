package com.bulkmate.common.mail;

public interface EmailSender {
    /** Best effort, never throws to the caller (used for account e-mails that carry one-time links). */
    void send(String to, String subject, String body);

    /** Synchronous and throwing: used by the outbox worker so a failed delivery is retried with backoff. */
    void deliver(String to, String subject, String body);
}
