package com.bulkmate.catalog;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** One retailer's offer for one variant. The price is what the store ADVERTISED at extractedAt, never a supplier quotation. */
@Entity
@Table(name = "product_listings")
@Getter
@Setter
public class ProductListing extends BaseEntity {
    private UUID productId;
    private UUID variantId;
    private String providerCode;
    private String storeHost;
    @Column(columnDefinition = "text")
    private String canonicalUrl;
    @Column(columnDefinition = "text")
    private String sourceUrl;
    private String title;
    private BigDecimal advertisedPrice;
    private String currency;
    private String availability;
    private String extractionSource;
    private BigDecimal extractionConfidence;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private Map<String, Object> fieldProvenance = new LinkedHashMap<>();
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private List<String> warnings = new ArrayList<>();
    @Enumerated(EnumType.STRING)
    private VerificationStatus verificationStatus = VerificationStatus.UNVERIFIED;
    private Instant extractedAt;
    private UUID submittedBy;
}
