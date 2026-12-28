package com.bulkmate.catalog;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A purchasable unit of a product (size/colour/pack). Two variants are only "the same" when explicitly matched or confirmed. */
@Entity
@Table(name = "product_variants")
@Getter
@Setter
public class ProductVariant extends BaseEntity {
    private UUID productId;
    /** Set when a user/admin confirmed this variant is the same item as another; points at the root, never a chain. */
    private UUID canonicalVariantId;
    private String name;
    private String sku;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private Map<String, String> attributes = new LinkedHashMap<>();
    private String variantKey;
    private BigDecimal measureValue;
    private String measureUnit;
    private int packageQuantity = 1;

    public UUID rootId() {
        return canonicalVariantId != null ? canonicalVariantId : getId();
    }
}
