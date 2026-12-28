package com.bulkmate.groups;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "buying_groups")
@Getter
@Setter
public class BuyingGroup extends BaseEntity {
    public enum LockPolicy { ON_TARGET, AT_DEADLINE }
    public enum FulfillmentType { DELIVERY, PICKUP }

    private String title;
    @Column(columnDefinition = "text")
    private String description;
    private UUID variantId;
    private UUID listingId;
    private UUID organizerId;
    @Enumerated(EnumType.STRING)
    private GroupStatus status = GroupStatus.DRAFT;
    private int targetQuantity;
    private int committedQuantity;
    private int participantCount;
    private int minParticipants = 1;
    private Integer maxQuantity;
    private Integer maxQuantityPerUser;
    private String unitLabel = "unit";
    private String currency;
    private BigDecimal retailUnitPrice;
    @Enumerated(EnumType.STRING)
    private LockPolicy lockPolicy = LockPolicy.ON_TARGET;
    private Instant startsAt;
    private Instant deadline;
    private int paymentWindowHours = 48;
    private Instant paymentDeadline;
    @Enumerated(EnumType.STRING)
    private FulfillmentType fulfillmentType;
    @Column(columnDefinition = "text")
    private String pickupLocation;
    private String deliveryRegion;
    private String countryCode;
    private BigDecimal sharedCostTotal = BigDecimal.ZERO;
    private UUID acceptedQuoteId;
    private UUID supplierId;
    private BigDecimal finalUnitPrice;
    private BigDecimal finalTotal;
    private BigDecimal estimatedSavings;
    private BigDecimal quotedSavings;
    private BigDecimal verifiedSavings;
    private Instant lockedAt;
    private Instant fundedAt;
    private Instant completedAt;
    private String failureReason;
    /** Payment recovery (V10): how many times the payment deadline was extended, and what recovery is currently waiting for (null, WAITING, AWAITING_CONSENT). */
    private int paymentExtensions;
    private String recoveryState;
    private Instant recoveryDeadline;

    /** The only way status changes: rejects any move the state machine does not allow. */
    public void moveTo(GroupStatus next) {
        if (!status.canMoveTo(next)) {
            throw ApiException.conflict("INVALID_GROUP_TRANSITION", "A group in " + status + " cannot move to " + next);
        }
        status = next;
    }

    public boolean targetMet() {
        return committedQuantity >= targetQuantity && participantCount >= minParticipants;
    }
}
