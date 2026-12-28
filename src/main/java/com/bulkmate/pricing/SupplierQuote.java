package com.bulkmate.pricing;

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

/** A supplier's binding-intent price offer. Its tiers live in price_tiers (quote_id). Distinct from the retailer's advertised price. */
@Entity
@Table(name = "supplier_quotes")
@Getter
@Setter
public class SupplierQuote extends BaseEntity {
    public enum Status { SUBMITTED, ACCEPTED, REJECTED, EXPIRED, WITHDRAWN }

    private UUID supplierId;
    private UUID variantId;
    private UUID groupId;
    private String currency;
    private int minOrderQuantity = 1;
    private BigDecimal sharedCost = BigDecimal.ZERO;
    private Integer leadTimeDays;
    private Instant validUntil;
    @Enumerated(EnumType.STRING)
    private Status status = Status.SUBMITTED;
    @Column(columnDefinition = "text")
    private String notes;
}
