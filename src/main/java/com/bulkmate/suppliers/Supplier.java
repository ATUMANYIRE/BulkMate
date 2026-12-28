package com.bulkmate.suppliers;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "suppliers")
@Getter
@Setter
public class Supplier extends BaseEntity {
    public enum Status { PENDING_VERIFICATION, ACTIVE, SUSPENDED }
    public enum IntegrationMode { MANUAL, SIMULATED, API }

    private UUID userId;
    private String businessName;
    private String contactName;
    private String contactEmail;
    private String contactPhone;
    private String countryCode;
    @Column(columnDefinition = "text")
    private String addressText;
    @Enumerated(EnumType.STRING)
    private Status status = Status.PENDING_VERIFICATION;
    @Enumerated(EnumType.STRING)
    private IntegrationMode integrationMode = IntegrationMode.MANUAL;
    private int totalOrders;
    private int completedOrders;
    private int failedOrders;
}
