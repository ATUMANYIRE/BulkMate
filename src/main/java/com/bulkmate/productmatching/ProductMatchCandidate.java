package com.bulkmate.productmatching;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "product_match_candidates")
@Getter
@Setter
public class ProductMatchCandidate extends BaseEntity {
    public enum Status { AUTO_MATCHED, SUGGESTED, CONFIRMED, REJECTED }

    private UUID sourceListingId;
    private UUID sourceVariantId;
    private UUID candidateVariantId;
    @Enumerated(EnumType.STRING)
    private MatchType matchType;
    private BigDecimal confidence;
    @Enumerated(EnumType.STRING)
    private Status status;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private List<String> explanation = new ArrayList<>();
    private UUID resolvedBy;
    private Instant resolvedAt;
}
