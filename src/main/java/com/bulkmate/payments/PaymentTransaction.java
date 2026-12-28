package com.bulkmate.payments;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "payment_transactions")
@Getter
@Setter
public class PaymentTransaction extends BaseEntity {
    private UUID intentId;
    private String providerCode;
    private String providerTransactionId;
    private BigDecimal amount;
    private String currency;
    private String status;
    private String failureCode;
    private String failureMessage;
    private boolean simulated;
}
