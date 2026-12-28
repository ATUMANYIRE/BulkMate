package com.bulkmate.commitments;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/** Append-only history of a commitment (no version/updated_at columns). */
@Entity
@Table(name = "commitment_events")
@Getter
@Setter
public class CommitmentEvent {
    @Id
    private UUID id = UUID.randomUUID();
    private UUID commitmentId;
    private String eventType;
    private Integer oldQuantity;
    private Integer newQuantity;
    private String detail;
    private UUID actorId;
    private Instant createdAt;
}
