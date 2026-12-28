package com.bulkmate.commitments;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public final class CommitmentDtos {
    private CommitmentDtos() {}

    public record JoinRequest(@Min(1) @Max(1_000_000) int quantity, UUID addressId) {}

    public record UpdateRequest(@Min(1) @Max(1_000_000) int quantity) {}

    public record CostView(BigDecimal unitPrice, BigDecimal goodsTotal, BigDecimal sharedCostShare, BigDecimal platformFee, BigDecimal total, boolean binding) {}

    public record CommitmentDto(UUID id, UUID groupId, UUID userId, int quantity, String unitLabel, String currency, Commitment.Status status,
                                Map<String, String> deliveryAddress, CostView cost, BigDecimal estimatedUnitPrice, Instant createdAt, Instant cancelledAt,
                                UUID paymentIntentId) {}
}
