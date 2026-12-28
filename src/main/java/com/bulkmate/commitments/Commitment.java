package com.bulkmate.commitments;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "commitments")
@Getter
@Setter
public class Commitment extends BaseEntity {
    public enum Status {
        ACTIVE, CANCELLED, LOCKED, PAYMENT_PENDING, PAID, REFUNDED, FULFILLED;

        /** A commitment that still counts for the group (one live commitment per user per group). */
        public boolean isLive() {
            return this == ACTIVE || this == LOCKED || this == PAYMENT_PENDING || this == PAID || this == FULFILLED;
        }
    }

    private UUID groupId;
    private UUID userId;
    private int quantity;
    private String unitLabel;
    private String currency;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private Map<String, String> deliveryAddress;
    private BigDecimal estimatedUnitPrice;
    private BigDecimal estimatedTotal;
    private BigDecimal finalUnitPrice;
    private BigDecimal finalGoodsTotal;
    private BigDecimal sharedCostShare;
    private BigDecimal platformFee;
    private BigDecimal finalTotal;
    @Enumerated(EnumType.STRING)
    private Status status = Status.ACTIVE;
    private Instant cancelledAt;
}
