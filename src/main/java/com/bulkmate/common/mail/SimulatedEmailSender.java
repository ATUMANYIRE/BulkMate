package com.bulkmate.common.mail;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/**
 * SIMULATED e-mail: used when no SMTP host is configured. Nothing leaves the process; the last messages are kept in
 * memory so a developer (or a test) can read verification/reset links via the dev-only endpoint.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnExpression("'${spring.mail.host:}'.isEmpty()")
public class SimulatedEmailSender implements EmailSender {
    private static final int MAX = 500;
    private final ConcurrentLinkedDeque<EmailMessage> outbox = new ConcurrentLinkedDeque<>();
    private final Clock clock;

    @Override
    public void send(String to, String subject, String body) {
        deliver(to, subject, body);
    }

    @Override
    public void deliver(String to, String subject, String body) {
        outbox.addFirst(new EmailMessage(to, subject, body, Instant.now(clock)));
        while (outbox.size() > MAX) outbox.pollLast();
        log.info("[SIMULATED EMAIL] subject='{}' (not delivered, no SMTP configured)", subject);
    }

    public List<EmailMessage> messages() {
        return List.copyOf(outbox);
    }
}
