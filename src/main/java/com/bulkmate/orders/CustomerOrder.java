package com.bulkmate.orders;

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

/** One participant's order inside a group purchase (table "orders"). */
@Entity
@Table(name = "orders")
@Getter
@Setter
public class CustomerOrder extends BaseEntity {
    public enum Status {
        AWAITING_PURCHASE, ALLOCATED, SHIPPED, READY_FOR_PICKUP, DELIVERED, EXCEPTION, CANCELLED, REFUNDED;

        public boolean isTerminal() {
            return this == DELIVERED || this == CANCELLED || this == REFUNDED;
        }
    }

    private UUID groupId;
    private UUID userId;
    private UUID commitmentId;
    private UUID purchaseOrderId;
    @Enumerated(EnumType.STRING)
    private Status status = Status.AWAITING_PURCHASE;
    private int quantity;
    private int allocatedQuantity;
    private BigDecimal amountPaid;
    private String currency;
    @Enumerated(EnumType.STRING)
    private com.bulkmate.groups.BuyingGroup.FulfillmentType fulfillmentType;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private Map<String, String> deliveryAddress;
    @Column(columnDefinition = "text")
    private String pickupLocation;
    private Instant deliveredAt;
}
