package com.bulkmate.notifications;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxPayloads;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.users.UserService;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores each notification once (user + dedupe key) so the feed is always complete, then pushes over WebSocket and e-mail according to the user's preferences. Delivery problems
 * are logged and never propagate to the business transaction that caused the event.
 */
@Service
@RequiredArgsConstructor
public class NotificationService {
    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private final NotificationRepository repo;
    private final JdbcTemplate jdbc;
    private final UserService userService;
    private final OutboxService outbox;
    private final SimpMessagingTemplate ws;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    private final Clock clock;

    public record NotificationDto(UUID id, String type, String title, String body, Map<String, Object> data, Instant readAt, Instant createdAt) {}

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean notify(UUID userId, String type, String title, String body, Map<String, Object> data, String dedupeKey) {
        var prefs = userService.prefsFor(userId);
        String json;
        try {
            json = mapper.writeValueAsString(data == null ? Map.of() : data);
        } catch (Exception e) {
            json = "{}";
        }
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("INSERT INTO notifications (id, user_id, type, title, body, data, dedupe_key) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?) ON CONFLICT DO NOTHING",
                id, userId, type, title, body, json, dedupeKey);
        if (inserted == 0) return false;                               // already delivered once
        try {
            if (prefs.isInAppNotifications()) ws.convertAndSendToUser(userId.toString(), "/queue/notifications", Map.of("type", type, "title", title, "body", String.valueOf(body), "data", data == null ? Map.of() : data));
        } catch (RuntimeException e) {
            log.warn("WebSocket push failed for {}: {}", type, e.toString());
        }
        // E-mail is delivered by the outbox, committed with the notification itself: a crash or an SMTP outage can delay it, never lose it.
        if (prefs.isEmailNotifications()) {
            outbox.enqueue(OutboxEventType.EMAIL_SEND, "Notification", id, new OutboxPayloads.EmailSend(id), "email:" + id);
        }
        return true;
    }

    @Transactional(readOnly = true)
    public PageResponse<NotificationDto> mine(UUID userId, boolean unreadOnly, Pageable p) {
        return PageResponse.of(unreadOnly ? repo.findByUserIdAndReadAtIsNull(userId, p) : repo.findByUserId(userId, p), NotificationService::dto);
    }

    @Transactional(readOnly = true)
    public long unread(UUID userId) {
        return repo.countByUserIdAndReadAtIsNull(userId);
    }

    @Transactional
    public NotificationDto markRead(UUID userId, UUID id) {
        Notification n = repo.findByIdAndUserId(id, userId).orElseThrow(() -> ApiException.notFound("Notification"));
        if (n.getReadAt() == null) n.setReadAt(Instant.now(clock));
        return dto(n);
    }

    @Transactional
    public int markAllRead(UUID userId) {
        return repo.markAllRead(userId, Instant.now(clock));
    }

    static NotificationDto dto(Notification n) {
        return new NotificationDto(n.getId(), n.getType(), n.getTitle(), n.getBody(), n.getData(), n.getReadAt(), n.getCreatedAt());
    }
}
