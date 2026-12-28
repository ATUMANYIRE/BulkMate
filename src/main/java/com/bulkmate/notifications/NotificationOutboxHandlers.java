package com.bulkmate.notifications;

import com.bulkmate.common.mail.EmailSender;
import com.bulkmate.identity.UserRepository;
import com.bulkmate.outbox.OutboxEvent;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxException;
import com.bulkmate.outbox.OutboxHandler;
import com.bulkmate.outbox.OutboxPayloads;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.users.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.sql.Timestamp;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** NOTIFICATION_DELIVER: a durable domain event becomes notifications (idempotent per notification). */
@Component
@RequiredArgsConstructor
class NotificationDeliverHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final ObjectMapper mapper;
    private final NotificationDispatcher dispatcher;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.NOTIFICATION_DELIVER;
    }

    @Override
    public void handle(OutboxEvent e) throws Exception {
        var p = outbox.read(e, OutboxPayloads.NotificationDeliver.class);
        Class<?> cls = NotificationDispatcher.KINDS.get(p.kind());
        if (cls == null) throw OutboxException.permanent("UNKNOWN_KIND", "Unknown notification kind " + p.kind());
        dispatcher.dispatch(mapper.readValue(p.eventJson(), cls), p.eventKey());
    }
}

/** ORDER_TRACKING_UPDATE: tells the customer their order was dispatched / is ready / was delivered. */
@Component
@RequiredArgsConstructor
class OrderTrackingHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final NotificationDispatcher dispatcher;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.ORDER_TRACKING_UPDATE;
    }

    @Override
    public void handle(OutboxEvent e) {
        var p = outbox.read(e, OutboxPayloads.OrderTrackingUpdate.class);
        dispatcher.orderTracking(p.orderId(), p.update());
    }
}

/**
 * EMAIL_SEND: reads the message and the recipient's address at send time (neither is copied into the outbox) and delivers it. SMTP errors are
 * retried with backoff. E-mail cannot be exactly-once: a crash between sending and recording can send it twice, which email_sent_at makes rare.
 */
@Component
@RequiredArgsConstructor
class EmailSendHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final NotificationRepository notificationsRepo;
    private final UserRepository users;
    private final UserService userService;
    private final EmailSender sender;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.EMAIL_SEND;
    }

    @Override
    public void handle(OutboxEvent e) {
        var p = outbox.read(e, OutboxPayloads.EmailSend.class);
        Notification n = notificationsRepo.findById(p.notificationId()).orElse(null);
        if (n == null) return;                                                       // deleted with its user
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT email_sent_at IS NOT NULL FROM notifications WHERE id = ?", Boolean.class, n.getId()))) return;   // an earlier delivery already sent it
        var user = users.findById(n.getUserId()).filter(u -> u.isEmailVerified()).orElse(null);
        if (user == null || !userService.prefsFor(n.getUserId()).isEmailNotifications()) return;
        try {
            sender.deliver(user.getEmail(), "[BulkMate] " + n.getTitle(), n.getBody() == null ? n.getTitle() : n.getBody());
        } catch (RuntimeException ex) {
            throw OutboxException.retryable("SMTP_" + ex.getClass().getSimpleName(), "E-mail delivery failed", ex);
        }
        jdbc.update("UPDATE notifications SET email_sent_at = ? WHERE id = ?", Timestamp.from(Instant.now(clock)), n.getId());
    }
}
