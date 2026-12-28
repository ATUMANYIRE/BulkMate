package com.bulkmate.outbox;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Producer side of the outbox. {@link #enqueue} writes in the caller's transaction: if that transaction rolls back the event never
 * existed, and if it commits the event is durable. Nothing here talks to an external system.
 */
@Service
@RequiredArgsConstructor
public class OutboxService {
    private final OutboxStore store;
    private final ObjectMapper mapper;
    private final AuditService audit;
    private final Clock clock;

    /** @return false when {@code dedupeKey} was already used (the earlier event stands). */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean enqueue(OutboxEventType type, String aggregateType, UUID aggregateId, Object payload, String dedupeKey) {
        return enqueue(type, aggregateType, aggregateId, payload, dedupeKey, Instant.now(clock));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean enqueue(OutboxEventType type, String aggregateType, UUID aggregateId, Object payload, String dedupeKey, Instant availableAt) {
        if (!type.payloadClass().isInstance(payload)) {
            throw new IllegalArgumentException(type + " carries " + type.payloadClass().getSimpleName() + ", not " + (payload == null ? "null" : payload.getClass().getSimpleName()));
        }
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot serialise " + type + " payload", e);
        }
        String corr = MDC.get("requestId");
        return store.insert(UUID.randomUUID(), type.name(), aggregateType, aggregateId.toString(), json, type.currentVersion(), dedupeKey, availableAt,
                corr != null ? corr : UUID.randomUUID().toString());
    }

    /** Admin action: puts one dead-lettered event back in the queue. Audited. */
    @Transactional
    public void replay(UUID actor, UUID id) {
        OutboxStore.Row r = store.find(id).orElseThrow(() -> ApiException.notFound("Outbox event"));
        if (r.status() != OutboxStatus.DEAD_LETTER) {
            throw ApiException.conflict("NOT_REPLAYABLE", "Only dead-lettered events can be replayed (this one is " + r.status() + ")");
        }
        if (!store.replay(id, Instant.now(clock))) throw ApiException.conflict("NOT_REPLAYABLE", "The event changed state; reload and try again");
        audit.record(actor, "OUTBOX_EVENT_REPLAYED", "OutboxEvent", id, Map.of("type", r.type(), "previousError", String.valueOf(r.lastError())));
    }

    public <T> T read(OutboxEvent e, Class<T> payloadClass) {
        try {
            return mapper.readValue(e.payload(), payloadClass);
        } catch (Exception ex) {
            throw OutboxException.permanent("BAD_PAYLOAD", "Payload of " + e.type() + " v" + e.schemaVersion() + " cannot be read");
        }
    }
}
