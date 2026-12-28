package com.bulkmate.commitments;

import com.bulkmate.commitments.CommitmentDtos.*;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.common.idempotency.IdempotencyService;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupLifecycleService;
import com.bulkmate.groups.GroupParticipant;
import com.bulkmate.groups.GroupPricingService;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupRepositories.GroupParticipantRepository;
import com.bulkmate.groups.GroupService;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.pricing.PricingService;
import com.bulkmate.users.Address;
import com.bulkmate.users.UserService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Joining a group is a commitment, not a payment: nothing is charged here. Every change takes the group row lock first, so
 * concurrent joins can never push a group past its limits or miscount participants.
 */
@Service
@RequiredArgsConstructor
public class CommitmentService {
    private static final List<Commitment.Status> LIVE = Arrays.stream(Commitment.Status.values()).filter(Commitment.Status::isLive).toList();

    private final CommitmentRepository commitments;
    private final BuyingGroupRepository groups;
    private final GroupParticipantRepository participants;
    private final GroupLifecycleService lifecycle;
    private final GroupService groupService;
    private final GroupPricingService groupPricing;
    private final PricingService pricing;
    private final UserService userService;
    private final IdempotencyService idempotency;
    private final PaymentIntentRepository intents;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @Transactional
    public CommitmentDto join(AuthenticatedUser me, UUID groupId, JoinRequest r, String idempotencyKey) {
        return idempotency.execute(me.id(), idempotencyKey, "join:" + groupId, r, CommitmentDto.class, () -> doJoin(me, groupId, r));
    }

    private CommitmentDto doJoin(AuthenticatedUser me, UUID groupId, JoinRequest r) {
        groupService.requireVerified(me);
        BuyingGroup g = groups.lockById(groupId).orElseThrow(() -> ApiException.notFound("Group"));
        if (g.getStatus() == GroupStatus.DRAFT) throw ApiException.notFound("Group");
        requireOpen(g);
        checkLimits(g, r.quantity(), 0);
        if (commitments.findFirstByGroupIdAndUserIdAndStatusIn(groupId, me.id(), LIVE).isPresent()) {
            throw ApiException.conflict("ALREADY_COMMITTED", "You already have a commitment in this group; change its quantity instead");
        }
        Commitment c = new Commitment();
        c.setGroupId(groupId);
        c.setUserId(me.id());
        c.setQuantity(r.quantity());
        c.setUnitLabel(g.getUnitLabel());
        c.setCurrency(g.getCurrency());
        if (g.getFulfillmentType() == BuyingGroup.FulfillmentType.DELIVERY) c.setDeliveryAddress(snapshot(me.id(), r.addressId()));
        commitments.save(c);
        lifecycle.history(c, "JOINED", null, r.quantity(), null, me.id());
        GroupParticipant p = participants.findByGroupIdAndUserId(groupId, me.id()).orElseGet(GroupParticipant::new);
        p.setGroupId(groupId);
        p.setUserId(me.id());
        p.setStatus("JOINED");
        p.setJoinedAt(Instant.now(clock));
        p.setLeftAt(null);
        participants.save(p);
        return afterChange(g, c.getId(), me.id(), () -> events.publishEvent(new DomainEvents.ParticipantJoined(groupId, me.id(), r.quantity())));
    }

    @Transactional
    public CommitmentDto update(AuthenticatedUser me, UUID id, UpdateRequest r, String idempotencyKey) {
        return idempotency.execute(me.id(), idempotencyKey, "update:" + id, r, CommitmentDto.class, () -> doUpdate(me, id, r));
    }

    private CommitmentDto doUpdate(AuthenticatedUser me, UUID id, UpdateRequest r) {
        Commitment peek = owned(me, id);
        BuyingGroup g = groups.lockById(peek.getGroupId()).orElseThrow();
        Commitment c = commitments.findById(id).orElseThrow();
        requireActive(c);
        requireOpen(g);
        checkLimits(g, r.quantity(), c.getQuantity());
        int old = c.getQuantity();
        c.setQuantity(r.quantity());
        lifecycle.history(c, "QUANTITY_CHANGED", old, r.quantity(), null, me.id());
        return afterChange(g, id, me.id(), () -> { });
    }

    /** Withdraws before the group locks. Idempotent: cancelling a cancelled commitment returns it unchanged. */
    @Transactional
    public CommitmentDto cancel(AuthenticatedUser me, UUID id) {
        Commitment peek = owned(me, id);
        BuyingGroup g = groups.lockById(peek.getGroupId()).orElseThrow();
        Commitment c = commitments.findById(id).orElseThrow();
        if (c.getStatus() == Commitment.Status.CANCELLED) return dto(c, g);
        requireActive(c);
        if (!g.getStatus().acceptsCommitments()) throw ApiException.conflict("COMMITMENT_LOCKED", "The group has locked; commitments can no longer be withdrawn");
        c.setStatus(Commitment.Status.CANCELLED);
        c.setCancelledAt(Instant.now(clock));
        lifecycle.history(c, "CANCELLED", c.getQuantity(), null, "withdrawn by participant", me.id());
        participants.findByGroupIdAndUserId(g.getId(), me.id()).ifPresent(p -> {
            p.setStatus("LEFT");
            p.setLeftAt(Instant.now(clock));
        });
        return afterChange(g, id, me.id(), () -> { });
    }

    @Transactional(readOnly = true)
    public PageResponse<CommitmentDto> mine(UUID userId, Pageable p) {
        var page = commitments.findByUserIdOrderByCreatedAtDesc(userId, p);
        // load the groups, tiers, shared costs, intents and fee settings for the whole page up front: no queries per row
        Map<UUID, BuyingGroup> gs = new java.util.HashMap<>();
        groups.findAllById(page.getContent().stream().map(Commitment::getGroupId).distinct().toList()).forEach(g -> gs.put(g.getId(), g));
        Map<UUID, List<com.bulkmate.pricing.PriceTier>> tiers = groupPricing.activeTiers(gs.values());
        Map<UUID, BigDecimal> shared = groupPricing.sharedCosts(gs.values());
        Map<UUID, UUID> intentIds = new java.util.HashMap<>();
        intents.findByCommitmentIdIn(page.getContent().stream().map(Commitment::getId).toList()).forEach(i -> intentIds.put(i.getCommitmentId(), i.getId()));
        BigDecimal feePercent = pricing.feePercent(), feeFixed = pricing.feeFixed();
        return PageResponse.of(page, c -> {
            BuyingGroup g = java.util.Objects.requireNonNull(gs.get(c.getGroupId()), "group");
            return dto(c, g, () -> PricingService.unitPriceFor(tiers.get(g.getId()), Math.max(1, g.getCommittedQuantity())), () -> shared.get(g.getId()),
                    feePercent, feeFixed, intentIds.get(c.getId()));
        });
    }

    @Transactional(readOnly = true)
    public CommitmentDto get(AuthenticatedUser me, UUID id) {
        Commitment c = owned(me, id);
        return dto(c, groups.findById(c.getGroupId()).orElseThrow());
    }

    // ---- internals ------------------------------------------------------------------------------------------------------

    /** Recount, move the group through its lifecycle, then refresh estimates last (it clears the persistence context). */
    private CommitmentDto afterChange(BuyingGroup g, UUID commitmentId, UUID userId, Runnable publish) {
        commitments.flush();
        g.setCommittedQuantity((int) commitments.activeQuantity(g.getId()));
        g.setParticipantCount((int) commitments.activeCount(g.getId()));
        lifecycle.evaluate(g);
        groups.saveAndFlush(g);
        groupPricing.refreshEstimates(g);
        events.publishEvent(new DomainEvents.GroupProgressUpdated(g.getId()));
        publish.run();
        BuyingGroup fresh = groups.findById(g.getId()).orElseThrow();
        return dto(commitments.findById(commitmentId).orElseThrow(), fresh);
    }

    private void requireOpen(BuyingGroup g) {
        if (!g.getStatus().acceptsCommitments()) throw ApiException.conflict("GROUP_NOT_OPEN", "This group is " + g.getStatus() + " and is not accepting commitments");
        if (!Instant.now(clock).isBefore(g.getDeadline())) throw ApiException.conflict("GROUP_DEADLINE_PASSED", "The deadline for this group has passed");
    }

    private void requireActive(Commitment c) {
        if (c.getStatus() != Commitment.Status.ACTIVE) throw ApiException.conflict("COMMITMENT_LOCKED", "Commitment is " + c.getStatus() + " and can no longer be changed");
    }

    private void checkLimits(BuyingGroup g, int newQuantity, int currentOwn) {
        if (g.getMaxQuantityPerUser() != null && newQuantity > g.getMaxQuantityPerUser()) {
            throw ApiException.unprocessable("QUANTITY_EXCEEDS_PER_USER_LIMIT", "At most " + g.getMaxQuantityPerUser() + " " + g.getUnitLabel() + " per participant");
        }
        if (g.getMaxQuantity() != null && g.getCommittedQuantity() - currentOwn + newQuantity > g.getMaxQuantity()) {
            throw ApiException.conflict("GROUP_FULL", "Only " + Math.max(0, g.getMaxQuantity() - g.getCommittedQuantity() + currentOwn) + " " + g.getUnitLabel() + " remain in this group");
        }
    }

    private Map<String, String> snapshot(UUID userId, UUID addressId) {
        Address a = addressId != null ? userService.requireOwnedAddress(userId, addressId)
                : userService.defaultAddress(userId).orElseThrow(() -> ApiException.unprocessable("ADDRESS_REQUIRED", "A delivery address is required for delivery groups"));
        Map<String, String> m = new LinkedHashMap<>();
        m.put("recipientName", a.getRecipientName());
        m.put("line1", a.getLine1());
        m.put("line2", a.getLine2());
        m.put("city", a.getCity());
        m.put("region", a.getRegion());
        m.put("postalCode", a.getPostalCode());
        m.put("countryCode", a.getCountryCode());
        m.put("phone", a.getPhone());
        m.values().removeIf(java.util.Objects::isNull);
        return m;
    }

    private Commitment owned(AuthenticatedUser me, UUID id) {
        return commitments.findById(id).filter(c -> c.getUserId().equals(me.id())).orElseThrow(() -> ApiException.notFound("Commitment"));
    }

    private CommitmentDto dto(Commitment c, BuyingGroup g) {
        return dto(c, g, () -> groupPricing.currentUnitPrice(g), () -> groupPricing.sharedCost(g), pricing.feePercent(), pricing.feeFixed(),
                intents.findByCommitmentId(c.getId()).map(i -> i.getId()).orElse(null));
    }

    private CommitmentDto dto(Commitment c, BuyingGroup g, java.util.function.Supplier<BigDecimal> unitPrice, java.util.function.Supplier<BigDecimal> sharedCost,
                              BigDecimal feePercent, BigDecimal feeFixed, UUID intentId) {
        CostView cost;
        if (c.getFinalTotal() != null) {
            cost = new CostView(c.getFinalUnitPrice(), c.getFinalGoodsTotal(), c.getSharedCostShare(), c.getPlatformFee(), c.getFinalTotal(), true);
        } else if (c.getStatus() == Commitment.Status.ACTIVE) {
            var e = pricing.estimate(g.getCurrency(), unitPrice.get(), c.getQuantity(), sharedCost.get(), g.getCommittedQuantity(), feePercent, feeFixed);
            cost = new CostView(e.unitPrice(), e.goodsTotal(), e.sharedCostShare(), e.platformFee(), e.total(), false);
        } else {
            cost = null;
        }
        return new CommitmentDto(c.getId(), c.getGroupId(), c.getUserId(), c.getQuantity(), c.getUnitLabel(), c.getCurrency(), c.getStatus(),
                c.getDeliveryAddress(), cost, c.getEstimatedUnitPrice(), c.getCreatedAt(), c.getCancelledAt(), intentId);
    }
}
