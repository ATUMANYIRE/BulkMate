package com.bulkmate.notifications;

import com.bulkmate.common.events.DomainEvents.*;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupRepositories.GroupParticipantRepository;
import com.bulkmate.orders.OrderRepositories.OrderRepository;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Turns one durable domain event into notifications. Runs from the outbox worker, so it may run more than once for the same event:
 * every notification carries a dedupe key, so a repeat creates nothing new.
 */
@Component
@RequiredArgsConstructor
public class NotificationDispatcher {
    /** The only event types that may be read back from an outbox payload. */
    static final Map<String, Class<?>> KINDS = Map.ofEntries(
            Map.entry("GroupCreated", GroupCreated.class), Map.entry("ParticipantJoined", ParticipantJoined.class), Map.entry("TargetReached", TargetReached.class),
            Map.entry("PaymentRequested", PaymentRequested.class), Map.entry("PaymentConfirmed", PaymentConfirmed.class), Map.entry("PaymentFailed", PaymentFailed.class),
            Map.entry("GroupFunded", GroupFunded.class), Map.entry("GroupFailed", GroupFailed.class), Map.entry("GroupCancelled", GroupCancelled.class),
            Map.entry("GroupPurchased", GroupPurchased.class), Map.entry("GroupCompleted", GroupCompleted.class), Map.entry("RefundIssued", RefundIssued.class),
            Map.entry("PaymentDeadlineExtended", PaymentDeadlineExtended.class), Map.entry("RepricingProposed", RepricingProposed.class), Map.entry("GroupShrunk", GroupShrunk.class));

    private final NotificationService notifications;
    private final BuyingGroupRepository groups;
    private final GroupParticipantRepository participants;
    private final OrderRepository orders;

    public static String kindOf(Object event) {
        return KINDS.entrySet().stream().filter(e -> e.getValue().isInstance(event)).map(Map.Entry::getKey).findFirst().orElse(null);
    }

    public void dispatch(Object ev, String key) {
        switch (ev) {
            case GroupCreated e -> notifications.notify(e.organizerId(), "GROUP_PUBLISHED", "Your group is live", "\"" + title(e.groupId()) + "\" is now open for participants.", Map.of("groupId", e.groupId()), "GROUP_PUBLISHED:" + e.groupId());
            case ParticipantJoined e -> {
                notifications.notify(e.userId(), "COMMITMENT_CREATED", "You joined a group", "You committed to " + e.quantity() + " in \"" + title(e.groupId()) + "\". You will only be asked to pay once the target is reached.", Map.of("groupId", e.groupId()), "COMMITMENT_CREATED:" + e.groupId() + ":" + e.userId());
                groups.findById(e.groupId()).ifPresent(g -> {
                    // everyone else who booked (and the organiser) hears about it, without names
                    // shortcut: one notification per booker per join, digest them if groups reach hundreds of bookers
                    Set<UUID> others = audience(e.groupId(), true);
                    others.remove(e.userId());
                    int left = Math.max(0, g.getTargetQuantity() - g.getCommittedQuantity());
                    String body = "Someone booked " + e.quantity() + " in \"" + g.getTitle() + "\". " + (left == 0 ? "The target is reached." : left + " still needed.");
                    others.forEach(u -> notifications.notify(u, "PARTICIPANT_JOINED", "New booking", body, Map.of("groupId", e.groupId()), "PARTICIPANT_JOINED:" + e.groupId() + ":" + e.userId()));
                });
            }
            case TargetReached e -> toAll(audience(e.groupId(), true), "TARGET_REACHED", "Target reached", "\"" + title(e.groupId()) + "\" reached its target quantity.", e.groupId(), Map.of("groupId", e.groupId()));
            case PaymentRequested e -> notifications.notify(e.userId(), "PAYMENT_REQUESTED", "Payment requested",
                    "The group \"" + title(e.groupId()) + "\" is locked. Please pay " + e.amount().toPlainString() + " " + e.currency() + " before " + e.expiresAt() + ".",
                    Map.of("groupId", e.groupId(), "paymentIntentId", e.intentId(), "amount", e.amount(), "currency", e.currency()), "PAYMENT_REQUESTED:" + e.intentId());
            case PaymentConfirmed e -> notifications.notify(e.userId(), "PAYMENT_CONFIRMED", "Payment received", "Your payment for \"" + title(e.groupId()) + "\" was received.", Map.of("groupId", e.groupId(), "paymentIntentId", e.intentId()), "PAYMENT_CONFIRMED:" + e.intentId());
            case PaymentFailed e -> notifications.notify(e.userId(), "PAYMENT_FAILED", "Payment failed", "Your payment attempt for \"" + title(e.groupId()) + "\" did not go through. You can try again before the deadline.", Map.of("groupId", e.groupId(), "paymentIntentId", e.intentId()), "PAYMENT_FAILED:" + e.intentId() + ":" + key);
            case GroupFunded e -> toAll(audience(e.groupId(), true), "GROUP_FUNDED", "Group fully funded", "Everyone paid for \"" + title(e.groupId()) + "\". The purchase will be placed with the supplier.", e.groupId(), Map.of("groupId", e.groupId()));
            case GroupFailed e -> toAll(audience(e.groupId(), true), "GROUP_FAILED", "Group did not go ahead", "\"" + title(e.groupId()) + "\" failed (" + e.reason() + "). Anything you paid is being refunded.", e.groupId(), Map.of("groupId", e.groupId(), "reason", e.reason()));
            case GroupCancelled e -> toAll(audience(e.groupId(), true), "GROUP_CANCELLED", "Group cancelled", "\"" + title(e.groupId()) + "\" was cancelled. Anything you paid is being refunded.", e.groupId(), Map.of("groupId", e.groupId()));
            case GroupPurchased e -> toAll(audience(e.groupId(), true), "GROUP_PURCHASED", "Goods purchased", "The supplier purchased the goods for \"" + title(e.groupId()) + "\".", e.groupId(), Map.of("groupId", e.groupId()));
            case GroupCompleted e -> toAll(audience(e.groupId(), true), "GROUP_COMPLETED", "Group completed", "\"" + title(e.groupId()) + "\" is complete. Thank you!", e.groupId(), Map.of("groupId", e.groupId()));
            case RefundIssued e -> notifications.notify(e.userId(), "REFUND_ISSUED", "Refund issued", "A refund of " + e.amount().toPlainString() + " " + e.currency() + " was issued (" + e.reason() + ").", Map.of("paymentIntentId", e.intentId(), "amount", e.amount(), "currency", e.currency()), "REFUND_ISSUED:" + e.intentId() + ":" + e.reason() + ":" + e.amount());
            case PaymentDeadlineExtended e -> notifications.notify(e.userId(), "PAYMENT_DEADLINE_EXTENDED", "More time to pay", "Not everyone in \"" + title(e.groupId()) + "\" has paid yet. Your payment deadline is now " + e.newDeadline() + ".",
                    Map.of("groupId", e.groupId()), "PAYMENT_DEADLINE_EXTENDED:" + e.groupId() + ":" + e.userId() + ":" + e.newDeadline());
            case RepricingProposed e -> notifications.notify(e.userId(), "REPRICING_PROPOSED", "Your approval is needed", "Some participants in \"" + title(e.groupId()) + "\" did not pay. The group can still go ahead if you accept a lower amount of "
                    + e.newTotal().toPlainString() + " " + e.currency() + " (instead of " + e.oldTotal().toPlainString() + "; the difference is refunded). Respond before " + e.respondBy() + " or everyone is refunded. Nothing changes without your answer.",
                    Map.of("groupId", e.groupId(), "commitmentId", e.commitmentId(), "oldTotal", e.oldTotal(), "newTotal", e.newTotal(), "currency", e.currency()), "REPRICING_PROPOSED:" + e.commitmentId());
            case GroupShrunk e -> notifications.notify(e.userId(), e.dropped() ? "REMOVED_FROM_GROUP" : "GROUP_GOING_AHEAD", e.dropped() ? "You were removed from the group" : "The group is going ahead",
                    e.dropped() ? "Your payment for \"" + title(e.groupId()) + "\" was not completed in time, so the group went ahead without you. You have not been charged."
                            : "\"" + title(e.groupId()) + "\" is going ahead with the participants who paid.", Map.of("groupId", e.groupId()), "GROUP_SHRUNK:" + e.groupId() + ":" + e.userId());
            default -> throw new IllegalArgumentException("Not a notifiable event: " + ev.getClass().getSimpleName());
        }
    }

    /** Customer-facing order tracking messages (dispatched, ready for pickup, delivered). */
    public void orderTracking(UUID orderId, String update) {
        orders.findById(orderId).ifPresent(o -> {
            String t = title(o.getGroupId());
            switch (update) {
                case "DISPATCHED" -> notifications.notify(o.getUserId(), "ORDER_DISPATCHED", "Your order has shipped", "Your order for \"" + t + "\" is on its way.", Map.of("orderId", o.getId()), "ORDER_DISPATCHED:" + o.getId());
                case "READY_FOR_PICKUP" -> notifications.notify(o.getUserId(), "ORDER_READY_FOR_PICKUP", "Ready for pickup", "Your order for \"" + t + "\" is ready at " + o.getPickupLocation() + ".", Map.of("orderId", o.getId()), "ORDER_READY_FOR_PICKUP:" + o.getId());
                case "DELIVERED" -> notifications.notify(o.getUserId(), "ORDER_DELIVERED", "Order delivered", "Your order for \"" + t + "\" was delivered.", Map.of("orderId", o.getId()), "ORDER_DELIVERED:" + o.getId());
                default -> throw new IllegalArgumentException("Unknown tracking update " + update);
            }
        });
    }

    private Set<UUID> audience(UUID groupId, boolean includeOrganizer) {
        Set<UUID> ids = new LinkedHashSet<>();
        participants.findByGroupIdAndStatusOrderByJoinedAtAsc(groupId, "JOINED").forEach(p -> ids.add(p.getUserId()));
        if (includeOrganizer) groups.findById(groupId).ifPresent(g -> ids.add(g.getOrganizerId()));
        return ids;
    }

    private void toAll(Set<UUID> users, String type, String title, String body, UUID entity, Map<String, Object> data) {
        for (UUID u : users) notifications.notify(u, type, title, body, data, type + ":" + entity);
    }

    private String title(UUID groupId) {
        return groups.findById(groupId).map(BuyingGroup::getTitle).orElse("your group");
    }
}
