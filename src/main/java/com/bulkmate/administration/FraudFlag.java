package com.bulkmate.administration;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "fraud_flags")
@Getter
@Setter
public class FraudFlag extends BaseEntity {
    private UUID userId;
    private UUID groupId;
    private UUID paymentIntentId;
    private String reason;
    private String severity;
    private String status = "OPEN";
    private UUID createdBy;
    private UUID resolvedBy;
    private Instant resolvedAt;
}
