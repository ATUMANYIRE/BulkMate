package com.bulkmate.outbox;

import java.time.Instant;
import java.util.UUID;

/** A claimed outbox row as seen by a handler. {@code attempts} already includes the current attempt. */
public record OutboxEvent(UUID id, String type, String aggregateType, String aggregateId, String payload, int schemaVersion, int attempts,
                          String correlationId, Instant createdAt, String lockedBy) {
    public UUID aggregateUuid() {
        return UUID.fromString(aggregateId);
    }
}
