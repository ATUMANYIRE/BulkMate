package com.bulkmate.suppliers;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/** What the platform buys from the supplier once a group is fully funded. unitCost here is the VERIFIED cost. */
@Entity
@Table(name = "purchase_orders")
@Getter
@Setter
public class PurchaseOrder extends BaseEntity {
    public enum Status { DRAFT, SUBMITTED, PURCHASED, FAILED, CANCELLED }

    private UUID groupId;
    private UUID supplierId;
    private UUID quoteId;
    @Enumerated(EnumType.STRING)
    private Status status = Status.DRAFT;
    private String currency;
    private int orderedQuantity;
    private Integer purchasedQuantity;
    private BigDecimal unitCost;
    private BigDecimal sharedCost = BigDecimal.ZERO;
    private BigDecimal totalCost;
    private String supplierReference;
    private String failureReason;
    @Column(columnDefinition = "text")
    private String notes;
    private Instant submittedAt;
    private Instant purchasedAt;
}
