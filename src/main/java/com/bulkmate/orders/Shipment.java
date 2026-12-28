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
@Table(name = "shipments")
@Getter
@Setter
public class Shipment extends BaseEntity {
    private UUID orderId;
    private String carrier;
    private String trackingNumber;
    private String status = "PENDING";
    private Instant shippedAt;
    private Instant estimatedDelivery;
    private Instant deliveredAt;
    @Column(columnDefinition = "text")
    private String notes;
}
