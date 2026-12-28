package com.bulkmate.payments;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;

/**
 * A request for one participant to pay one locked commitment. Exists only after the group has locked (commit-then-pay).
 * Status changes go through {@link PaymentStateService} only, which enforces {@link Status#canMoveTo} and records history.
 */
@Entity
@Table(name = "payment_intents")
@Getter
@Setter
public class PaymentIntent extends BaseEntity {
    /**
     * CREATED: row exists, provider not asked yet. PENDING: provider accepted the request, waiting for the payer. PROCESSING: the provider
     * reports the payer's approval is in flight. FAILED: the last attempt failed and a fresh attempt needs the participant's action.
     * REQUIRES_REVIEW: our records and the provider's disagree; nothing moves until a person decides. REJECTED/EXPIRED/CANCELLED/REFUNDED are final.
     */
    public enum Status {
        CREATED, PENDING, PROCESSING, SUCCEEDED, FAILED, EXPIRED, REJECTED, CANCELLED, REFUND_PENDING, PARTIALLY_REFUNDED, REFUNDED, REQUIRES_REVIEW,
        /** Legacy name of PENDING, never written by this version. */
        @Deprecated REQUIRES_PAYMENT;

        private static final Map<Status, Set<Status>> NEXT = Map.ofEntries(
                Map.entry(CREATED, EnumSet.of(PENDING, PROCESSING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
                Map.entry(PENDING, EnumSet.of(PROCESSING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
                Map.entry(REQUIRES_PAYMENT, EnumSet.of(PENDING, PROCESSING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
                Map.entry(PROCESSING, EnumSet.of(PENDING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
                Map.entry(FAILED, EnumSet.of(CREATED, PENDING, PROCESSING, SUCCEEDED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
                Map.entry(REQUIRES_REVIEW, EnumSet.of(CREATED, PENDING, FAILED, SUCCEEDED, EXPIRED, CANCELLED, REJECTED)),
                Map.entry(SUCCEEDED, EnumSet.of(REFUND_PENDING, PARTIALLY_REFUNDED, REFUNDED)),
                Map.entry(REFUND_PENDING, EnumSet.of(SUCCEEDED, PARTIALLY_REFUNDED, REFUNDED)),
                Map.entry(PARTIALLY_REFUNDED, EnumSet.of(REFUND_PENDING, REFUNDED)),
                Map.entry(REFUNDED, EnumSet.noneOf(Status.class)),
                Map.entry(EXPIRED, EnumSet.noneOf(Status.class)),
                Map.entry(CANCELLED, EnumSet.noneOf(Status.class)),
                Map.entry(REJECTED, EnumSet.noneOf(Status.class)));

        public boolean canMoveTo(Status next) {
            return NEXT.get(this).contains(next);
        }

        public boolean isFinal() {
            return NEXT.get(this).isEmpty();
        }

        /** A successful provider result may still be accepted for the intent in this state (the group must also be awaiting payment). */
        public boolean acceptsPayment() {
            return this == CREATED || this == PENDING || this == PROCESSING || this == FAILED || this == REQUIRES_PAYMENT;
        }

        /** Not paid and not closed: counts as outstanding for the group and is closed when the group fails or is cancelled. */
        public boolean isOutstanding() {
            return acceptsPayment() || this == REQUIRES_REVIEW;
        }

        /** A paying transaction exists for this intent (even if it is being or has been refunded). */
        public boolean isPaid() {
            return this == SUCCEEDED || this == REFUND_PENDING || this == PARTIALLY_REFUNDED || this == REFUNDED;
        }
    }

    private UUID commitmentId;
    private UUID groupId;
    private UUID userId;
    private String providerCode;
    private String providerReference;
    private BigDecimal amount;
    private String currency;
    @Enumerated(EnumType.STRING)
    @Setter(AccessLevel.NONE)
    private Status status = Status.CREATED;
    private String idempotencyKey;
    @Column(columnDefinition = "text")
    private String checkoutUrl;
    private Instant expiresAt;
    private int failureCount;
    private String lastFailureCode;
    private boolean simulated;
    private Instant paidAt;
    private int attempt = 1;
    private Instant initiatedAt;
    private String payerMsisdn;
    private String payerNetwork;

    /** Only {@link PaymentStateService} calls this, so every move is validated and recorded. */
    void moveTo(Status next) {
        if (status == next) return;
        if (!status.canMoveTo(next)) {
            throw ApiException.conflict("INVALID_PAYMENT_TRANSITION", "A payment in " + status + " cannot move to " + next);
        }
        status = next;
    }
}
