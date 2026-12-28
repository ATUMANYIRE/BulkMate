package com.bulkmate.orders;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "disputes")
@Getter
@Setter
public class Dispute extends BaseEntity {
    private UUID orderId;
    private UUID groupId;
    private UUID userId;
    @Column(columnDefinition = "text")
    private String reason;
    private String status = "OPEN";
    @Column(columnDefinition = "text")
    private String resolution;
    private UUID resolvedBy;
}
