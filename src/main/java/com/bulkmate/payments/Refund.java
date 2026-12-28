package com.bulkmate.payments;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "refunds")
@Getter
@Setter
public class Refund extends BaseEntity {
    private UUID transactionId;
    private UUID intentId;
    private BigDecimal amount;
    private String currency;
    private String reason;
    private String status;
    private String providerRefundId;
    private String idempotencyKey;
    private String failureMessage;
    private boolean simulated;
    private java.time.Instant completedAt;
}
