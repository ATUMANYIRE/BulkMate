package com.bulkmate.pricing;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/** A tier covers [minQuantity, next tier's minQuantity - 1]. Owned by exactly one group (working tiers) or one supplier quote. */
@Entity
@Table(name = "price_tiers")
@Getter
@Setter
public class PriceTier extends BaseEntity {
    public enum Source { ESTIMATED, SUPPLIER_QUOTED }

    private UUID groupId;
    private UUID quoteId;
    private int minQuantity;
    private BigDecimal unitPrice;
    @Enumerated(EnumType.STRING)
    private Source source;
}
