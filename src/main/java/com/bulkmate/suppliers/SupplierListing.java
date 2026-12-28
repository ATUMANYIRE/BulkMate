package com.bulkmate.suppliers;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/** Declares that a supplier can source a catalog variant. Not a price: prices only come from quotes. */
@Entity
@Table(name = "supplier_listings")
@Getter
@Setter
public class SupplierListing extends BaseEntity {
    private UUID supplierId;
    private UUID variantId;
    private String supplierSku;
    private int minOrderQuantity = 1;
    private Integer leadTimeDays;
    private boolean active = true;
}
