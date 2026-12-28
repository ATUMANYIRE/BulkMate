package com.bulkmate.groups;

import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentEvent;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentEventRepository;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.domain.Money;
import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.common.events.InternalEvents;
import com.bulkmate.common.settings.PlatformSettingsService;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.orders.CustomerOrder;
import com.bulkmate.orders.DistributionService;
import com.bulkmate.orders.OrderRepositories.OrderRepository;
import com.bulkmate.orders.OrderService;
import com.bulkmate.payments.PaymentIntent;
import com.bulkmate.payments.PaymentIntentService;
import com.bulkmate.payments.PaymentProviders;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.RefundService;
import com.bulkmate.pricing.PricingRepositories.SupplierQuoteRepository;
import com.bulkmate.pricing.PricingService;
import com.bulkmate.pricing.SupplierQuote;
import com.bulkmate.suppliers.ProcurementService;
import com.bulkmate.suppliers.PurchaseOrder;
import com.bulkmate.suppliers.Supplier;
import com.bulkmate.suppliers.SupplierRepositories.PurchaseOrderRepository;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The only writer of group status. Every entry point holds the group row lock (taken first, before any child row), so concurrent
 * joins, webhooks, supplier confirmations and scheduler runs serialize per group.
 */
@Service
@RequiredArgsConstructor
public class GroupLifecycleService {
    private static final Logger log = LoggerFactory.getLogger(GroupLifecycleService.class);
    private final BuyingGroupRepository groups;
    private final CommitmentRepository commitments;
    private final CommitmentEventRepository commitmentEvents;
    private final GroupPricingService groupPricing;
    private final GroupService groupService;
    private final PricingService pricing;
    private final PlatformSettingsService settings;
    private final SupplierQuoteRepository quotes;
    private final SupplierRepository suppliers;
    private final PurchaseOrderRepository purchaseOrders;
    private final GroupRecoveryService recovery;
    private final com.bulkmate.common.config.BulkMateProperties props;
    private final JdbcTemplate jdbc;
    private final PaymentIntentService paymentIntents;
    private final PaymentIntentRepository intents;
    private final PaymentProviders paymentProviders;
    private final RefundService refunds;
    private final ProcurementService procurement;
    private final OrderService orderService;
    private final OrderRepository orders;
    private final DistributionService distribution;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    // ---- organizer / admin commands -------------------------------------------------------------------------------------

    @Transactional
    public GroupDtos.GroupDto publish(AuthenticatedUser me, UUID id) {
        BuyingGroup g = lock(id);
        groupService.requireManager(me, g);
        groupService.requireVerified(me);
        if (g.getStatus() != GroupStatus.DRAFT) throw ApiException.conflict("INVALID_GROUP_TRANSITION", "Only a draft can be published (status " + g.getStatus() + ")");
        if (!g.getDeadline().isAfter(Instant.now(clock))) throw ApiException.conflict("DEADLINE_PASSED", "The deadline has already passed; extend it first");
        g.moveTo(GroupStatus.OPEN);
        audit.record(me.id(), "GROUP_PUBLISHED", "BuyingGroup", id, Map.of());
        events.publishEvent(new DomainEvents.GroupCreated(g.getId(), g.getOrganizerId()));
        return groupService.dto(g, me);
    }

    @Transactional
    public GroupDtos.GroupDto cancel(AuthenticatedUser me, UUID id, String reason) {
        BuyingGroup g = lock(id);
        groupService.requireManager(me, g);
        if (!me.isAdmin() && g.getStatus().ordinal() > GroupStatus.TARGET_REACHED.ordinal()) {
            throw ApiException.conflict("GROUP_LOCKED", "A locked group can only be cancelled by an administrator");
        }
        terminate(g, GroupStatus.CANCELLED, reason == null || reason.isBlank() ? "CANCELLED_BY_" + (g.getOrganizerId().equals(me.id()) ? "ORGANIZER" : "ADMIN") : reason, me.id());
        return groupService.dto(g, me);
    }

    /** Organizer decides to close the group now that the target is met (needed for AT_DEADLINE groups that should not wait). */
    @Transactional
    public GroupDtos.GroupDto lockNow(AuthenticatedUser me, UUID id) {
        BuyingGroup g = lock(id);
        groupService.requireManager(me, g);
        if (g.getStatus() != GroupStatus.TARGET_REACHED) throw ApiException.conflict("TARGET_NOT_REACHED", "Only a group that has reached its target can be locked (status " + g.getStatus() + ")");
        LockResult r = tryLock(g);
        if (r != LockResult.LOCKED) throw ApiException.conflict("CANNOT_LOCK_YET", r == LockResult.NO_QUOTE ? "A supplier quote must be accepted before this group can lock" : "Payments are currently unavailable");
        audit.record(me.id(), "GROUP_LOCKED", "BuyingGroup", id, Map.of());
        return groupService.dto(g, me);
    }

    @Transactional
    public GroupDtos.GroupDto acceptQuote(AuthenticatedUser me, UUID groupId, UUID quoteId) {
        BuyingGroup g = lock(groupId);
        groupService.requireManager(me, g);
        if (!g.getStatus().acceptsCommitments()) throw ApiException.conflict("GROUP_NOT_OPEN", "Quotes can only be accepted before the group locks");
        SupplierQuote q = quotes.findById(quoteId).filter(x -> groupId.equals(x.getGroupId())).orElseThrow(() -> ApiException.notFound("Quote"));
        if (q.getStatus() == SupplierQuote.Status.ACCEPTED && quoteId.equals(g.getAcceptedQuoteId())) return groupService.dto(g, me);
        if (q.getStatus() != SupplierQuote.Status.SUBMITTED) throw ApiException.conflict("QUOTE_NOT_AVAILABLE", "Quote is " + q.getStatus());
        if (!q.getValidUntil().isAfter(Instant.now(clock))) {
            q.setStatus(SupplierQuote.Status.EXPIRED);
            throw ApiException.conflict("QUOTE_EXPIRED", "This quote has expired");
        }
        if (q.getMinOrderQuantity() > g.getTargetQuantity()) throw ApiException.unprocessable("QUOTE_MOQ_ABOVE_TARGET", "The supplier's minimum order (" + q.getMinOrderQuantity() + ") exceeds this group's target");
        Supplier s = suppliers.findById(q.getSupplierId()).orElseThrow();
        if (s.getStatus() != Supplier.Status.ACTIVE) throw ApiException.conflict("SUPPLIER_NOT_ACTIVE", "Supplier is " + s.getStatus());
        if (g.getAcceptedQuoteId() != null) quotes.findById(g.getAcceptedQuoteId()).ifPresent(old -> old.setStatus(SupplierQuote.Status.SUBMITTED));
        q.setStatus(SupplierQuote.Status.ACCEPTED);
        g.setAcceptedQuoteId(q.getId());
        g.setSupplierId(s.getId());
        audit.record(me.id(), "QUOTE_ACCEPTED", "BuyingGroup", groupId, Map.of("quoteId", quoteId.toString()));
        evaluate(g);
        GroupDtos.GroupDto out = groupService.dto(g, me);
        groupPricing.refreshEstimates(g);
        return out;
    }

    // ---- called by CommitmentService after any change to a group's commitments (group lock held) -----------------------

    public void evaluate(BuyingGroup g) {
        if (g.getStatus() == GroupStatus.OPEN && g.targetMet()) {
            g.moveTo(GroupStatus.TARGET_REACHED);
            events.publishEvent(new DomainEvents.TargetReached(g.getId()));
        } else if (g.getStatus() == GroupStatus.TARGET_REACHED && !g.targetMet()) {
            g.moveTo(GroupStatus.OPEN);
        }
        if (g.getStatus() == GroupStatus.TARGET_REACHED && g.getLockPolicy() == BuyingGroup.LockPolicy.ON_TARGET) tryLock(g);
    }

    public enum LockResult { LOCKED, NOT_READY, NO_QUOTE, NO_PAYMENT_PROVIDER }

    LockResult tryLock(BuyingGroup g) {
        if (g.getStatus() != GroupStatus.TARGET_REACHED) return LockResult.NOT_READY;
        Instant now = Instant.now(clock);
        if (g.getAcceptedQuoteId() != null) {
            SupplierQuote q = quotes.findById(g.getAcceptedQuoteId()).orElseThrow();
            if (!q.getValidUntil().isAfter(now) || g.getCommittedQuantity() < q.getMinOrderQuantity()) {
                q.setStatus(SupplierQuote.Status.EXPIRED);
                g.setAcceptedQuoteId(null);
                g.setSupplierId(null);
            }
        }
        if (g.getAcceptedQuoteId() == null && settings.bool("pricing.require_supplier_quote", false)) return LockResult.NO_QUOTE;
        if (!paymentProviders.available()) return LockResult.NO_PAYMENT_PROVIDER;
        lock(g, now);
        return LockResult.LOCKED;
    }

    /** Freezes quantities and prices, then asks every participant to pay. Nobody is asked to pay before this point. */
    private void lock(BuyingGroup g, Instant now) {
        g.moveTo(GroupStatus.LOCKED);
        g.setLockedAt(now);
        List<Commitment> cs = commitments.findByGroupIdAndStatusInOrderByCreatedAtAscIdAsc(g.getId(), List.of(Commitment.Status.ACTIVE));
        var tiers = groupPricing.activeTiers(g);
        BigDecimal unit = PricingService.unitPriceFor(tiers, g.getCommittedQuantity());
        var lines = cs.stream().map(c -> new PricingService.Line(c.getId(), c.getQuantity())).toList();
        var costs = pricing.finalize(g.getCurrency(), unit, groupPricing.sharedCost(g), lines);
        BigDecimal total = Money.round(BigDecimal.ZERO, g.getCurrency());
        for (int i = 0; i < cs.size(); i++) {
            Commitment c = cs.get(i);
            var k = costs.get(i);
            c.setFinalUnitPrice(k.unitPrice());
            c.setFinalGoodsTotal(k.goodsTotal());
            c.setSharedCostShare(k.sharedCostShare());
            c.setPlatformFee(k.platformFee());
            c.setFinalTotal(k.total());
            c.setStatus(Commitment.Status.LOCKED);
            total = total.add(k.total());
            history(c, "LOCKED", c.getQuantity(), c.getQuantity(), "final price " + k.unitPrice(), null);
        }
        g.setFinalUnitPrice(unit);
        g.setFinalTotal(total);
        BigDecimal saved = PricingService.savings(g.getRetailUnitPrice(), unit, g.getCommittedQuantity(), g.getCurrency());
        if (groupPricing.quoted(g)) g.setQuotedSavings(saved);
        else g.setEstimatedSavings(saved);
        for (SupplierQuote q : quotes.findByGroupIdOrderByCreatedAtDesc(g.getId())) {
            if (q.getStatus() == SupplierQuote.Status.SUBMITTED) q.setStatus(SupplierQuote.Status.REJECTED);
        }
        g.setPaymentDeadline(now.plus(Duration.ofHours(g.getPaymentWindowHours())));
        g.moveTo(GroupStatus.PAYMENT_PENDING);
        for (Commitment c : cs) {
            paymentIntents.request(c, "BulkMate group purchase: " + g.getTitle(), g.getPaymentDeadline());
            c.setStatus(Commitment.Status.PAYMENT_PENDING);
        }
        log.info("Group {} locked at {} x {} ({} participants); payments requested", g.getId(), unit, g.getCommittedQuantity(), cs.size());
    }

    // ---- terminal failure / cancellation --------------------------------------------------------------------------------

    /** Ends a group that will not be bought. Unpaid commitments are cancelled and everything already paid is refunded (idempotently). */
    public void terminate(BuyingGroup g, GroupStatus end, String reason, UUID actor) {
        if (end != GroupStatus.FAILED && end != GroupStatus.CANCELLED) throw new IllegalArgumentException(end.name());
        boolean refundable = g.getStatus().mayHoldFunds();
        g.moveTo(end);
        g.setFailureReason(reason.length() > 200 ? reason.substring(0, 200) : reason);
        purchaseOrders.liveForGroup(g.getId()).ifPresent(po -> {
            if (po.getStatus() != PurchaseOrder.Status.PURCHASED) po.setStatus(PurchaseOrder.Status.CANCELLED);
        });
        paymentIntents.closeUnpaid(g.getId(), end == GroupStatus.FAILED ? PaymentIntent.Status.EXPIRED : PaymentIntent.Status.CANCELLED);
        for (Commitment c : commitments.findByGroupIdOrderByCreatedAtAscIdAsc(g.getId())) {
            switch (c.getStatus()) {
                case ACTIVE, LOCKED, PAYMENT_PENDING -> {
                    c.setStatus(Commitment.Status.CANCELLED);
                    c.setCancelledAt(Instant.now(clock));
                    history(c, "CANCELLED", c.getQuantity(), null, "group " + end + ": " + reason, actor);
                }
                case PAID -> {
                    var intent = intents.findByCommitmentId(c.getId()).orElseThrow();
                    refunds.refund(intent, null, "GROUP_" + end, "group");
                    history(c, "REFUNDED", c.getQuantity(), null, "group " + end + ": " + reason, actor);
                }
                default -> { }
            }
        }
        if (refundable) {
            for (CustomerOrder o : orders.findByGroupIdOrderByCreatedAtAscIdAsc(g.getId())) {
                if (!o.getStatus().isTerminal()) {
                    boolean back = commitments.findById(o.getCommitmentId()).map(c -> c.getStatus() == Commitment.Status.REFUNDED).orElse(false);
                    o.setStatus(back ? CustomerOrder.Status.REFUNDED : CustomerOrder.Status.EXCEPTION);
                }
            }
        }
        audit.record(actor, "GROUP_" + end, "BuyingGroup", g.getId(), Map.of("reason", reason));
        events.publishEvent(end == GroupStatus.FAILED ? new DomainEvents.GroupFailed(g.getId(), reason) : new DomainEvents.GroupCancelled(g.getId(), reason));
    }

    // ---- reactions to other modules (same transaction, group already locked by the publisher) ---------------------------

    @EventListener
    public void onPaymentSettled(InternalEvents.PaymentSettled e) {
        fundIfComplete(groups.findById(e.groupId()).orElseThrow());
    }

    /** FUNDED once nobody is still being asked to pay and at least one participant has paid. Group lock held by the caller. */
    private void fundIfComplete(BuyingGroup g) {
        if (g.getStatus() != GroupStatus.PAYMENT_PENDING) return;
        if (commitments.countByGroupIdAndStatus(g.getId(), Commitment.Status.PAYMENT_PENDING) > 0) return;
        if (commitments.countByGroupIdAndStatus(g.getId(), Commitment.Status.PAID) == 0) return;
        g.moveTo(GroupStatus.FUNDED);
        g.setFundedAt(Instant.now(clock));
        g.setRecoveryState(null);
        g.setRecoveryDeadline(null);
        orderService.createForGroup(g);
        events.publishEvent(new DomainEvents.GroupFunded(g.getId()));
        if (g.getAcceptedQuoteId() != null) {
            g.moveTo(GroupStatus.PURCHASING);
            procurement.submitFromQuote(g, null);
        }   // else: stays FUNDED until an administrator creates a purchase order
    }

    @EventListener
    public void onPurchaseRecorded(InternalEvents.PurchaseRecorded e) {
        BuyingGroup g = groups.findById(e.groupId()).orElseThrow();
        PurchaseOrder po = purchaseOrders.findById(e.purchaseOrderId()).orElseThrow();
        g.moveTo(GroupStatus.PURCHASED);
        g.setVerifiedSavings(PricingService.savings(g.getRetailUnitPrice(), po.getUnitCost(), po.getPurchasedQuantity(), g.getCurrency()));
        events.publishEvent(new DomainEvents.GroupPurchased(g.getId()));
        g.moveTo(GroupStatus.DISTRIBUTING);
        distribution.distribute(g, po);
    }

    @EventListener
    public void onPurchaseFailed(InternalEvents.PurchaseFailed e) {
        BuyingGroup g = groups.findById(e.groupId()).orElseThrow();
        terminate(g, GroupStatus.FAILED, "SUPPLIER_PURCHASE_FAILED" + (e.reason() == null ? "" : ": " + e.reason()), null);
    }

    @EventListener
    public void onOrderSettled(InternalEvents.OrderSettled e) {
        BuyingGroup g = groups.findById(e.groupId()).orElseThrow();
        if (g.getStatus() != GroupStatus.DISTRIBUTING) return;
        g.moveTo(GroupStatus.COMPLETED);
        g.setCompletedAt(Instant.now(clock));
        events.publishEvent(new DomainEvents.GroupCompleted(g.getId()));
    }

    // ---- scheduled work (also callable directly in tests) ---------------------------------------------------------------

    public record SweepReport(int examined, int changed, int errors) {}

    /** Groups past their deadline: OPEN ones fail, TARGET_REACHED ones lock (AT_DEADLINE) or fail if no required quote exists. */
    public SweepReport processDeadlines() {
        Instant now = Instant.now(clock);
        List<UUID> ids = groups.dueByDeadline(List.of(GroupStatus.OPEN, GroupStatus.TARGET_REACHED), now);
        int changed = 0, errors = 0;
        for (UUID id : ids) {
            try {
                Boolean did = tx.execute(s -> {
                    BuyingGroup g = groups.lockById(id).orElse(null);
                    if (g == null || !g.getStatus().acceptsCommitments() || g.getDeadline().isAfter(now)) return false;
                    if (g.getStatus() == GroupStatus.OPEN) {
                        terminate(g, GroupStatus.FAILED, "TARGET_NOT_REACHED", null);
                        return true;
                    }
                    LockResult r = tryLock(g);
                    if (r == LockResult.NO_QUOTE) terminate(g, GroupStatus.FAILED, "NO_SUPPLIER_QUOTE", null);
                    return r == LockResult.LOCKED || r == LockResult.NO_QUOTE;
                });
                if (Boolean.TRUE.equals(did)) changed++;
            } catch (RuntimeException ex) {
                errors++;
                log.error("Deadline processing failed for group {}: {}", id, ex.toString());
            }
        }
        return new SweepReport(ids.size(), changed, errors);
    }

    /**
     * The payment window (plus the configured grace period) closed without everyone paying. What happens next is the recovery policy:
     * ALL_OR_REFUND (default) fails the group and refunds everyone; WAIT_AND_RETRY grants a bounded number of extensions first;
     * SHRINK_IF_REPRICED lets the group go ahead with the participants who paid, only if nobody's amount would rise and everyone whose
     * amount would change accepts. Anything that cannot be done safely falls back to ALL_OR_REFUND.
     */
    public SweepReport processPaymentDeadlines() {
        Instant now = Instant.now(clock);
        Duration grace = props.payments().recovery().gracePeriod();
        List<UUID> ids = groups.paymentDeadlinePassed(now.minus(grace), now);
        int changed = 0, errors = 0;
        for (UUID id : ids) {
            try {
                Boolean did = tx.execute(s -> {
                    BuyingGroup g = groups.lockById(id).orElse(null);
                    return g != null && g.getStatus() == GroupStatus.PAYMENT_PENDING && recoverPayment(g, now, grace);
                });
                if (Boolean.TRUE.equals(did)) changed++;
            } catch (RuntimeException ex) {
                errors++;
                log.error("Payment-deadline processing failed for group {}: {}", id, ex.toString());
            }
        }
        return new SweepReport(ids.size(), changed, errors);
    }

    private boolean recoverPayment(BuyingGroup g, Instant now, Duration grace) {
        if ("AWAITING_CONSENT".equals(g.getRecoveryState())) {
            if (g.getRecoveryDeadline().isAfter(now)) return false;
            terminate(g, GroupStatus.FAILED, "REPRICING_NOT_ACCEPTED", null);
            return true;
        }
        if (g.getPaymentDeadline().plus(grace).isAfter(now)) return false;
        switch (recovery.policy()) {
            case WAIT_AND_RETRY -> {
                if (recovery.canExtend(g)) {
                    Instant next = recovery.extend(g, now);
                    for (UUID user : paymentIntents.extendOutstanding(g.getId(), next)) events.publishEvent(new DomainEvents.PaymentDeadlineExtended(g.getId(), user, next));
                    audit.record(null, "PAYMENT_DEADLINE_EXTENDED", "BuyingGroup", g.getId(), Map.of("until", next.toString(), "extension", g.getPaymentExtensions()));
                    return true;
                }
            }
            case SHRINK_IF_REPRICED -> {
                var plan = recovery.planShrink(g);
                switch (plan.plan()) {
                    case IMMEDIATE -> {
                        shrink(g, plan);
                        return true;
                    }
                    case CONSENT -> {
                        paymentIntents.closeUnpaid(g.getId(), PaymentIntent.Status.EXPIRED);      // from here on a late payment is refunded, so the proposal is computed on a fixed set
                        Instant respondBy = recovery.propose(g, plan, now);
                        for (var sh : plan.shares()) {
                            if (sh.changes()) events.publishEvent(new DomainEvents.RepricingProposed(g.getId(), sh.userId(), sh.commitmentId(), sh.oldTotal(), sh.newTotal(), g.getCurrency(), respondBy));
                        }
                        audit.record(null, "REPRICING_PROPOSED", "BuyingGroup", g.getId(), Map.of("respondBy", respondBy.toString()));
                        return true;
                    }
                    case INFEASIBLE -> log.info("Group {} cannot shrink ({}); refunding everyone", g.getId(), plan.reason());
                }
            }
            case ALL_OR_REFUND -> { }
        }
        terminate(g, GroupStatus.FAILED, "PAYMENT_DEADLINE_MISSED", null);
        return true;
    }

    /** A participant's answer to a repricing proposal. Declining ends the group (everyone is refunded); the last acceptance lets it go ahead. */
    public void respondToRepricing(UUID userId, UUID commitmentId, boolean accept) {
        UUID groupId = commitments.findById(commitmentId).filter(c -> c.getUserId().equals(userId)).map(Commitment::getGroupId).orElseThrow(() -> ApiException.notFound("Commitment"));
        tx.executeWithoutResult(s -> {
            BuyingGroup g = lock(groupId);
            Instant now = Instant.now(clock);
            if (g.getStatus() != GroupStatus.PAYMENT_PENDING || !"AWAITING_CONSENT".equals(g.getRecoveryState()) || !g.getRecoveryDeadline().isAfter(now)) {
                throw ApiException.conflict("NO_OPEN_PROPOSAL", "There is no repricing proposal waiting for an answer");
            }
            boolean allAccepted = recovery.respond(groupId, commitmentId, accept, now);
            audit.record(userId, accept ? "REPRICING_ACCEPTED" : "REPRICING_DECLINED", "Commitment", commitmentId, Map.of("groupId", groupId.toString()));
            if (!accept) {
                terminate(g, GroupStatus.FAILED, "REPRICING_DECLINED", userId);
            } else if (allAccepted) {
                var plan = recovery.planShrink(g);
                if (plan.plan() == GroupRecoveryService.Plan.INFEASIBLE || !recovery.consented(groupId, plan)) terminate(g, GroupStatus.FAILED, "REPRICING_NOT_ACCEPTED", userId);
                else shrink(g, plan);
            }
        });
    }

    /** Group continues with the participants who paid. Unpaid ones are dropped without charge; accepted lower amounts are applied and the difference refunded. */
    private void shrink(BuyingGroup g, GroupRecoveryService.ShrinkPlan plan) {
        Instant now = Instant.now(clock);
        paymentIntents.closeUnpaid(g.getId(), PaymentIntent.Status.EXPIRED);
        var byCommitment = new java.util.HashMap<UUID, GroupRecoveryService.Share>();
        plan.shares().forEach(sh -> byCommitment.put(sh.commitmentId(), sh));
        BigDecimal total = BigDecimal.ZERO;
        int participants = 0;
        for (Commitment c : commitments.findByGroupIdOrderByCreatedAtAscIdAsc(g.getId())) {
            switch (c.getStatus()) {
                case PAYMENT_PENDING -> {
                    c.setStatus(Commitment.Status.CANCELLED);
                    c.setCancelledAt(now);
                    history(c, "CANCELLED", c.getQuantity(), null, "payment not completed in time; the group went ahead without this commitment", null);
                    jdbc.update("UPDATE group_participants SET status = 'LEFT', left_at = ?, updated_at = ? WHERE group_id = ? AND user_id = ?", java.sql.Timestamp.from(now), java.sql.Timestamp.from(now), g.getId(), c.getUserId());
                    events.publishEvent(new DomainEvents.GroupShrunk(g.getId(), c.getUserId(), true));
                }
                case PAID -> {
                    var sh = byCommitment.get(c.getId());
                    BigDecimal old = c.getFinalTotal();
                    if (sh.changes()) {
                        c.setFinalUnitPrice(plan.unitPrice());
                        c.setFinalGoodsTotal(sh.goods());
                        c.setSharedCostShare(sh.shared());
                        c.setPlatformFee(sh.fee());
                        c.setFinalTotal(sh.newTotal());
                        history(c, "REPRICED", c.getQuantity(), c.getQuantity(), "accepted " + sh.newTotal() + " instead of " + old, c.getUserId());
                        refunds.refund(intents.findByCommitmentId(c.getId()).orElseThrow(), old.subtract(sh.newTotal()), "REPRICE_DIFFERENCE", "reprice:" + c.getId());
                    }
                    total = total.add(c.getFinalTotal());
                    participants++;
                    events.publishEvent(new DomainEvents.GroupShrunk(g.getId(), c.getUserId(), false));
                }
                default -> { }
            }
        }
        g.setCommittedQuantity(plan.quantity());
        g.setParticipantCount(participants);
        g.setFinalUnitPrice(plan.unitPrice());
        g.setFinalTotal(total);
        BigDecimal saved = PricingService.savings(g.getRetailUnitPrice(), plan.unitPrice(), plan.quantity(), g.getCurrency());
        if (groupPricing.quoted(g)) g.setQuotedSavings(saved);
        else g.setEstimatedSavings(saved);
        g.setRecoveryState(null);
        g.setRecoveryDeadline(null);
        audit.record(null, "GROUP_SHRUNK", "BuyingGroup", g.getId(), Map.of("participants", participants, "quantity", plan.quantity()));
        fundIfComplete(g);
    }

    // ---- helpers --------------------------------------------------------------------------------------------------------

    private BuyingGroup lock(UUID id) {
        return groups.lockById(id).orElseThrow(() -> ApiException.notFound("Group"));
    }

    public void history(Commitment c, String type, Integer oldQty, Integer newQty, String detail, UUID actor) {
        CommitmentEvent ev = new CommitmentEvent();
        ev.setCommitmentId(c.getId());
        ev.setEventType(type);
        ev.setOldQuantity(oldQty);
        ev.setNewQuantity(newQty);
        ev.setDetail(detail == null ? null : detail.substring(0, Math.min(200, detail.length())));
        ev.setActorId(actor);
        ev.setCreatedAt(Instant.now(clock));
        commitmentEvents.save(ev);
    }
}
