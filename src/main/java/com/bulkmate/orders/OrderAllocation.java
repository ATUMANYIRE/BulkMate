package com.bulkmate.orders;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "order_allocations")
@Getter
@Setter
public class OrderAllocation extends BaseEntity {
    private UUID orderId;
    private UUID purchaseOrderId;
    private int quantity;
}
