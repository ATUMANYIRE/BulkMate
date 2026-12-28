package com.bulkmate.common.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Cross-module facts published after state changes. Listeners (notifications, websocket) react after commit. */
public final class DomainEvents {
    private DomainEvents() {}

    public record GroupCreated(UUID groupId, UUID organizerId) {}
    public record ParticipantJoined(UUID groupId, UUID userId, int quantity) {}
    public record GroupProgressUpdated(UUID groupId) {}
    public record TargetReached(UUID groupId) {}
    public record PaymentRequested(UUID intentId, UUID userId, UUID groupId, BigDecimal amount, String currency, Instant expiresAt) {}
    public record PaymentConfirmed(UUID intentId, UUID userId, UUID groupId) {}
    public record PaymentFailed(UUID intentId, UUID userId, UUID groupId, String code) {}
    public record GroupFunded(UUID groupId) {}
    public record GroupFailed(UUID groupId, String reason) {}
    public record GroupCancelled(UUID groupId, String reason) {}
    public record GroupPurchased(UUID groupId) {}
    public record GroupCompleted(UUID groupId) {}
    public record OrderDispatched(UUID orderId) {}
    public record OrderReadyForPickup(UUID orderId) {}
    public record OrderDelivered(UUID orderId) {}
    public record PaymentDeadlineExtended(UUID groupId, UUID userId, Instant newDeadline) {}
    public record RepricingProposed(UUID groupId, UUID userId, UUID commitmentId, BigDecimal oldTotal, BigDecimal newTotal, String currency, Instant respondBy) {}
    /** The group went ahead without everyone: {@code dropped} participants did not pay in time and are out; the others keep their agreed amount (or the lower one they accepted). */
    public record GroupShrunk(UUID groupId, UUID userId, boolean dropped) {}
    public record RefundIssued(UUID userId, UUID intentId, BigDecimal amount, String currency, String reason) {}
}
