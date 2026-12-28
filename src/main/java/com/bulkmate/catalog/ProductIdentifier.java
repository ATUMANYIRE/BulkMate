package com.bulkmate.catalog;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "product_identifiers")
@Getter
@Setter
public class ProductIdentifier extends BaseEntity {
    public enum Type { GTIN, SKU, MPN }

    private UUID productId;
    private UUID variantId;
    @Enumerated(EnumType.STRING)
    @jakarta.persistence.Column(name = "id_type")
    private Type idType;
    private String value;
    private String format;
    /** '' for GTIN (global), store host for SKU, brand key for MPN. */
    private String scope = "";
}
