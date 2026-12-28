package com.bulkmate.suppliers;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.domain.Money;
import com.bulkmate.common.events.InternalEvents;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxPayloads;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.pricing.PricingRepositories.PriceTierRepository;
import com.bulkmate.pricing.PricingService;
import com.bulkmate.suppliers.SupplierDtos.*;
import com.bulkmate.suppliers.SupplierRepositories.PurchaseOrderRepository;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Turns a funded group into a purchase order and records what the supplier actually bought. This service never changes group
 * status except FUNDED -> PURCHASING for admin-created orders: it publishes {@link InternalEvents} and the group lifecycle reacts.
 */
@Service
@RequiredArgsConstructor
public class ProcurementService {
    private final PurchaseOrderRepository pos;
    private final SupplierRepository suppliers;
    private final SupplierProviders providers;
    private final BuyingGroupRepository groups;
    private final PriceTierRepository tiers;
    private final AuditService audit;
    private final OutboxService outbox;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    /** Group lock is held by the caller. Uses the accepted quote's tier price for the funded quantity. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PurchaseOrder submitFromQuote(BuyingGroup g, UUID actor) {
        Supplier s = suppliers.findById(g.getSupplierId()).orElseThrow();
        var quoteTiers = tiers.findByQuoteIdOrderByMinQuantityAsc(g.getAcceptedQuoteId());
        BigDecimal unit = PricingService.unitPriceFor(quoteTiers, g.getCommittedQuantity());
        return submit(g, s, g.getAcceptedQuoteId(), unit, g.getSharedCostTotal(), actor, null);
    }

    /** Admin-created purchase order for a funded group that had no accepted quote. */
    @Transactional
    public PurchaseOrderDto createManual(AuthenticatedUser admin, UUID groupId, ManualPurchaseOrderRequest r) {
        BuyingGroup g = groups.lockById(groupId).orElseThrow(() -> ApiException.notFound("Group"));
        if (g.getStatus() != GroupStatus.FUNDED) {
            throw ApiException.conflict("GROUP_NOT_AWAITING_PURCHASE", "Purchase orders can only be created for a funded group awaiting purchase (status " + g.getStatus() + ")");
        }
        if (pos.liveForGroup(groupId).isPresent()) throw ApiException.conflict("PURCHASE_ORDER_EXISTS", "This group already has a live purchase order");
        Supplier s = suppliers.findById(r.supplierId()).orElseThrow(() -> ApiException.notFound("Supplier"));
        if (s.getStatus() != Supplier.Status.ACTIVE) throw ApiException.conflict("SUPPLIER_NOT_ACTIVE", "Supplier is " + s.getStatus());
        BigDecimal shared = r.sharedCost() == null ? BigDecimal.ZERO : Money.round(r.sharedCost(), g.getCurrency());
        g.setSupplierId(s.getId());
        g.moveTo(GroupStatus.PURCHASING);
        return SupplierDtos.dto(submit(g, s, null, Money.unitPrice(r.unitCost()), shared, admin.id(), r.notes()));
    }

    private PurchaseOrder submit(BuyingGroup g, Supplier s, UUID quoteId, BigDecimal unitCost, BigDecimal shared, UUID actor, String notes) {
        SupplierProvider provider = providers.forMode(s.getIntegrationMode());
        PurchaseOrder po = new PurchaseOrder();
        po.setGroupId(g.getId());
        po.setSupplierId(s.getId());
        po.setQuoteId(quoteId);
        po.setCurrency(g.getCurrency());
        po.setOrderedQuantity(g.getCommittedQuantity());
        po.setUnitCost(unitCost);
        po.setSharedCost(shared);
        po.setNotes(notes);
        po.setStatus(PurchaseOrder.Status.SUBMITTED);
        po.setSubmittedAt(Instant.now(clock));
        pos.save(po);
        s.setTotalOrders(s.getTotalOrders() + 1);
        audit.record(actor, "PURCHASE_ORDER_SUBMITTED", "PurchaseOrder", po.getId(), Map.of("groupId", g.getId().toString(), "quantity", po.getOrderedQuantity()));
        if (provider.deferred()) {
            // The call to the supplier happens from the outbox, after this transaction (and the group lock) is released.
            outbox.enqueue(OutboxEventType.PURCHASE_ORDER_SUBMIT, "PurchaseOrder", po.getId(), new OutboxPayloads.PurchaseOrderSubmit(po.getId()), "po.submit:" + po.getId());
            return po;
        }
        applyResult(po, s, provider.submit(po));
        return po;
    }

    private void applyResult(PurchaseOrder po, Supplier s, SupplierProvider.Result res) {
        switch (res.state()) {
            case PURCHASED -> recordPurchase(po, s, res.purchasedQuantity(), res.reference(), null);
            case FAILED -> recordFailure(po, s, res.failureReason());
            case AWAITING_SUPPLIER_CONFIRMATION -> { /* a human confirms through the API */ }
        }
    }

    /** Worker side of a deferred submission. Idempotent; lock order: group, then purchase order. */
    @Transactional
    public void applyDeferred(UUID poId, SupplierProvider.Result res) {
        UUID groupId = pos.findById(poId).orElseThrow().getGroupId();
        groups.lockById(groupId).orElseThrow();
        PurchaseOrder po = pos.lockById(poId).orElseThrow();
        if (po.getStatus() != PurchaseOrder.Status.SUBMITTED) return;           // already decided (or the group was cancelled meanwhile)
        applyResult(po, suppliers.findById(po.getSupplierId()).orElseThrow(), res);
    }

    @Transactional
    public PurchaseOrderDto confirm(AuthenticatedUser me, UUID poId, ConfirmRequest r) {
        PurchaseOrder po = ownedLocked(me, poId);
        Supplier s = suppliers.findById(po.getSupplierId()).orElseThrow();
        if (r.purchasedQuantity() > po.getOrderedQuantity()) {
            throw ApiException.unprocessable("PURCHASED_EXCEEDS_ORDERED", "Purchased quantity cannot exceed the ordered quantity of " + po.getOrderedQuantity());
        }
        recordPurchase(po, s, r.purchasedQuantity(), r.supplierReference(), r.actualUnitCost() == null ? null : Money.unitPrice(r.actualUnitCost()));
        audit.record(me.id(), "PURCHASE_ORDER_CONFIRMED", "PurchaseOrder", po.getId(), Map.of("purchased", r.purchasedQuantity()));
        return SupplierDtos.dto(po);
    }

    @Transactional
    public PurchaseOrderDto reject(AuthenticatedUser me, UUID poId, String reason) {
        PurchaseOrder po = ownedLocked(me, poId);
        recordFailure(po, suppliers.findById(po.getSupplierId()).orElseThrow(), reason);
        audit.record(me.id(), "PURCHASE_ORDER_REJECTED", "PurchaseOrder", po.getId(), Map.of("reason", reason));
        return SupplierDtos.dto(po);
    }

    @Transactional(readOnly = true)
    public PurchaseOrderDto get(AuthenticatedUser me, UUID id) {
        PurchaseOrder po = pos.findById(id).orElseThrow(() -> ApiException.notFound("Purchase order"));
        authorize(me, po);
        return SupplierDtos.dto(po);
    }

    @Transactional(readOnly = true)
    public com.bulkmate.common.api.PageResponse<PurchaseOrderDto> mine(UUID userId, Pageable p) {
        Supplier s = suppliers.findByUserId(userId).orElseThrow(() -> ApiException.notFound("Supplier profile"));
        return com.bulkmate.common.api.PageResponse.of(pos.findBySupplierIdOrderByCreatedAtDesc(s.getId(), p), SupplierDtos::dto);
    }

    @Transactional(readOnly = true)
    public java.util.List<PurchaseOrderDto> forGroup(UUID groupId) {
        return pos.findByGroupIdOrderByCreatedAtDesc(groupId).stream().map(SupplierDtos::dto).toList();
    }

    public PurchaseOrder liveFor(UUID groupId) {
        return pos.liveForGroup(groupId).orElseThrow(() -> ApiException.conflict("NO_PURCHASE_ORDER", "The group has no live purchase order"));
    }

    // ---- internals ------------------------------------------------------------------------------------------------------

    /** Lock order: group, then purchase order. */
    private PurchaseOrder ownedLocked(AuthenticatedUser me, UUID poId) {
        UUID groupId = pos.findById(poId).orElseThrow(() -> ApiException.notFound("Purchase order")).getGroupId();
        groups.lockById(groupId).orElseThrow();
        PurchaseOrder po = pos.lockById(poId).orElseThrow(() -> ApiException.notFound("Purchase order"));
        authorize(me, po);
        if (po.getStatus() != PurchaseOrder.Status.SUBMITTED) {
            throw ApiException.conflict("PURCHASE_ORDER_NOT_OPEN", "Purchase order is " + po.getStatus() + " and can no longer be changed");
        }
        return po;
    }

    private void authorize(AuthenticatedUser me, PurchaseOrder po) {
        if (me.isAdmin()) return;
        Supplier s = suppliers.findById(po.getSupplierId()).orElseThrow();
        if (!s.getUserId().equals(me.id())) throw ApiException.notFound("Purchase order");
    }

    private void recordPurchase(PurchaseOrder po, Supplier s, int purchased, String reference, BigDecimal actualUnitCost) {
        po.setStatus(PurchaseOrder.Status.PURCHASED);
        po.setPurchasedQuantity(purchased);
        po.setSupplierReference(reference);
        if (actualUnitCost != null) po.setUnitCost(actualUnitCost);
        po.setTotalCost(Money.round(po.getUnitCost().multiply(BigDecimal.valueOf(purchased)), po.getCurrency()).add(po.getSharedCost()));
        po.setPurchasedAt(Instant.now(clock));
        s.setCompletedOrders(s.getCompletedOrders() + 1);
        // Hibernate flushes inserts before updates; the allocation-cap trigger must see purchased_quantity first.
        pos.saveAndFlush(po);
        outbox.enqueue(OutboxEventType.SUPPLIER_STATUS_UPDATE, "PurchaseOrder", po.getId(), new OutboxPayloads.SupplierStatusUpdate(po.getId(), "PURCHASED", reference), "po.status:" + po.getId() + ":PURCHASED");
        events.publishEvent(new InternalEvents.PurchaseRecorded(po.getGroupId(), po.getId()));
    }

    private void recordFailure(PurchaseOrder po, Supplier s, String reason) {
        po.setStatus(PurchaseOrder.Status.FAILED);
        po.setFailureReason(reason == null ? null : reason.substring(0, Math.min(300, reason.length())));
        s.setFailedOrders(s.getFailedOrders() + 1);
        outbox.enqueue(OutboxEventType.SUPPLIER_STATUS_UPDATE, "PurchaseOrder", po.getId(), new OutboxPayloads.SupplierStatusUpdate(po.getId(), "FAILED", null), "po.status:" + po.getId() + ":FAILED");
        events.publishEvent(new InternalEvents.PurchaseFailed(po.getGroupId(), po.getId(), po.getFailureReason()));
    }
}
