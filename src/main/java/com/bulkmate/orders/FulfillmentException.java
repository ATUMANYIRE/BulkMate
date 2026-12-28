package com.bulkmate.orders;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "fulfillment_exceptions")
@Getter
@Setter
public class FulfillmentException extends BaseEntity {
    private UUID orderId;
    private UUID groupId;
    private String type;
    @Column(columnDefinition = "text")
    private String description;
    private String status = "OPEN";
    private UUID reportedBy;
    private UUID resolvedBy;
    private Instant resolvedAt;
}
