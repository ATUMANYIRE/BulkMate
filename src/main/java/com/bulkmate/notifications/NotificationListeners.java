package com.bulkmate.notifications;

import com.bulkmate.common.events.DomainEvents.GroupProgressUpdated;
import com.bulkmate.common.events.DomainEvents.OrderDelivered;
import com.bulkmate.common.events.DomainEvents.OrderDispatched;
import com.bulkmate.common.events.DomainEvents.OrderReadyForPickup;
import com.bulkmate.groups.GroupService;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxPayloads;
import com.bulkmate.outbox.OutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Domain events that must reach people are written to the outbox IN the publisher's transaction: if it rolls back the notification never
 * existed, if it commits the notification cannot be lost (the worker delivers it, retrying as needed). Live group progress is the one
 * exception: it is a transient WebSocket broadcast of public numbers, sent after commit, best effort.
 */
@Component
@RequiredArgsConstructor
public class NotificationListeners {
    private static final Logger log = LoggerFactory.getLogger(NotificationListeners.class);
    private final OutboxService outbox;
    private final ObjectMapper mapper;
    private final GroupService groupService;
    private final SimpMessagingTemplate ws;

    @EventListener
    public void onDomainEvent(Object event) {
        UUID order = trackedOrder(event);
        if (order != null) {
            String update = event instanceof OrderDispatched ? "DISPATCHED" : event instanceof OrderReadyForPickup ? "READY_FOR_PICKUP" : "DELIVERED";
            outbox.enqueue(OutboxEventType.ORDER_TRACKING_UPDATE, "Order", order, new OutboxPayloads.OrderTrackingUpdate(order, update), "track:" + order + ":" + update);
            return;
        }
        String kind = NotificationDispatcher.kindOf(event);
        if (kind == null) return;
        try {
            UUID key = UUID.randomUUID();
            outbox.enqueue(OutboxEventType.NOTIFICATION_DELIVER, "DomainEvent", key, new OutboxPayloads.NotificationDeliver(kind, key.toString(), mapper.writeValueAsString(event)), "notify:" + key);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise " + kind, e);
        }
    }

    private static UUID trackedOrder(Object e) {
        if (e instanceof OrderDispatched d) return d.orderId();
        if (e instanceof OrderReadyForPickup r) return r.orderId();
        if (e instanceof OrderDelivered d) return d.orderId();
        return null;
    }

    /** Live progress for anyone watching a group page. Carries only public aggregate numbers. */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(GroupProgressUpdated e) {
        try {
            ws.convertAndSend("/topic/groups/" + e.groupId(), groupService.publicProgress(e.groupId()));
        } catch (RuntimeException ex) {
            log.error("Progress broadcast failed: {}", ex.toString());
        }
    }
}
