package com.bulkmate.groups;

import com.bulkmate.suppliers.SupplierDtos.TierRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class GroupDtos {
    private GroupDtos() {}

    public record CreateGroupRequest(
            @NotBlank @Size(max = 200) String title, @Size(max = 5000) String description,
            @NotNull UUID variantId, UUID listingId,
            @Min(1) @Max(10_000_000) int targetQuantity, @Min(1) Integer minParticipants, @Min(1) Integer maxQuantity, @Min(1) Integer maxQuantityPerUser,
            @Size(max = 32) String unitLabel, @Pattern(regexp = "[A-Za-z]{3}") String currency,
            BuyingGroup.LockPolicy lockPolicy, @NotNull Instant deadline, @Min(1) @Max(720) Integer paymentWindowHours,
            @NotNull BuyingGroup.FulfillmentType fulfillmentType, @Size(max = 500) String pickupLocation, @Size(max = 200) String deliveryRegion,
            @Pattern(regexp = "[A-Za-z]{2}") String countryCode,
            @DecimalMin("0") @Digits(integer = 15, fraction = 4) BigDecimal sharedCostTotal,
            @NotEmpty @Valid List<TierRequest> tiers, Boolean publish) {}

    public record UpdateGroupRequest(@Size(max = 200) String title, @Size(max = 5000) String description, Instant deadline, @Valid List<TierRequest> tiers) {}

    public record CancelRequest(@Size(max = 200) String reason) {}

    public record TierView(int minQuantity, BigDecimal unitPrice, String source, boolean current) {}

    public record NextTierView(int minQuantity, BigDecimal unitPrice, int unitsToUnlock, BigDecimal savingPerUnit) {}

    public record OrganizerView(UUID id, String displayName) {}

    public record GroupDto(
            UUID id, String title, String description, GroupStatus status,
            UUID productId, String productName, String brand, UUID variantId, String variantName, UUID listingId, String storeHost, String listingUrl,
            OrganizerView organizer,
            int targetQuantity, int committedQuantity, int participantCount, int minParticipants, Integer maxQuantity, Integer maxQuantityPerUser,
            int progressPercent, int remainingToTarget, String unitLabel, String currency,
            BigDecimal retailUnitPrice, String retailPriceBasis, String priceSource, List<TierView> tiers, BigDecimal currentUnitPrice, NextTierView nextTier,
            BigDecimal estimatedSavingPerUnit, BigDecimal estimatedSavingsSoFar, BigDecimal sharedCostTotal,
            BigDecimal platformFeePercent, BigDecimal platformFeeFixed, boolean awaitingSupplierQuote, UUID acceptedQuoteId,
            BuyingGroup.LockPolicy lockPolicy, Instant startsAt, Instant deadline, Instant paymentDeadline, int paymentWindowHours,
            BuyingGroup.FulfillmentType fulfillmentType, String pickupLocation, String deliveryRegion, String countryCode,
            BigDecimal finalUnitPrice, BigDecimal finalTotal, BigDecimal estimatedSavings, BigDecimal quotedSavings, BigDecimal verifiedSavings,
            String failureReason, Instant createdAt, Instant lockedAt, Instant fundedAt, Instant completedAt) {}

    public record ProgressDto(UUID groupId, GroupStatus status, int committedQuantity, int targetQuantity, int participantCount, int minParticipants,
                              int progressPercent, int remainingToTarget, boolean targetReached, BigDecimal currentUnitPrice, NextTierView nextTier,
                              long secondsRemaining) {}

    public record ParticipantDto(UUID userId, String displayName, int quantity, String commitmentStatus) {}
}
