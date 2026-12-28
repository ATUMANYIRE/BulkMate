package com.bulkmate.market;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import lombok.Getter;
import lombok.Setter;

/** Configurable delivery zone for a country. Reference data: the fee is whatever an administrator records, never a built-in local rate. */
@Entity
@Table(name = "delivery_zones")
@Getter
@Setter
public class DeliveryZone extends BaseEntity {
    private String countryCode;
    private String code;
    private String name;
    private String currency;
    private BigDecimal fee = BigDecimal.ZERO;
    private boolean active = true;
}
