package com.bulkmate.orders;

import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.common.events.InternalEvents;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.orders.OrderDtos.*;
import com.bulkmate.orders.OrderRepositories.*;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.RefundService;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Shipping, pickup, delivery, exceptions and disputes. Every method locks the group first, then the order. */
@Service
@RequiredArgsConstructor
public class FulfillmentService {
    private final OrderRepository orders;
    private final ShipmentRepository shipments;
    private final FulfillmentExceptionRepository exceptions;
    private final DisputeRepository disputes;
    private final BuyingGroupRepository groups;
    private final CommitmentRepository commitments;
    private final PaymentIntentRepository intents;
    private final RefundService refunds;
    private final OrderService orderService;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    private record Locked(CustomerOrder order, BuyingGroup group) {}

    private Locked lock(UUID orderId) {
        UUID groupId = orders.findById(orderId).orElseThrow(() -> ApiException.notFound("Order")).getGroupId();
        BuyingGroup g = groups.lockById(groupId).orElseThrow();
        return new Locked(orders.lockById(orderId).orElseThrow(), g);
    }

    private Locked lockStaff(AuthenticatedUser me, UUID orderId) {
        Locked l = lock(orderId);
        if (!orderService.canView(me, l.order(), l.group())) throw ApiException.notFound("Order");
        if (!orderService.isStaff(me, l.group())) throw ApiException.forbidden("Only the organizer, the supplier or an administrator can do this");
        return l;
    }

    @Transactional
    public OrderDto ship(AuthenticatedUser me, UUID orderId, ShipRequest r) {
        Locked l = lockStaff(me, orderId);
        CustomerOrder o = l.order();
        requireDistributing(l.group());
        if (o.getFulfillmentType() != BuyingGroup.FulfillmentType.DELIVERY) throw ApiException.conflict("NOT_A_DELIVERY_ORDER", "This order is for pickup");
        if (o.getStatus() != CustomerOrder.Status.ALLOCATED) throw ApiException.conflict("ORDER_NOT_SHIPPABLE", "Order is " + o.getStatus());
        Shipment s = new Shipment();
        s.setOrderId(o.getId());
        s.setCarrier(r == null ? null : r.carrier());
        s.setTrackingNumber(r == null ? null : r.trackingNumber());
        s.setEstimatedDelivery(r == null ? null : r.estimatedDelivery());
        s.setStatus("IN_TRANSIT");
        s.setShippedAt(Instant.now(clock));
        shipments.save(s);
        o.setStatus(CustomerOrder.Status.SHIPPED);
        events.publishEvent(new DomainEvents.OrderDispatched(o.getId()));
        audit.record(me.id(), "ORDER_SHIPPED", "CustomerOrder", o.getId(), Map.of());
        return orderService.dto(o, l.group());
    }

    @Transactional
    public OrderDto readyForPickup(AuthenticatedUser me, UUID orderId) {
        Locked l = lockStaff(me, orderId);
        CustomerOrder o = l.order();
        requireDistributing(l.group());
        if (o.getFulfillmentType() != BuyingGroup.FulfillmentType.PICKUP) throw ApiException.conflict("NOT_A_PICKUP_ORDER", "This order is for delivery");
        if (o.getStatus() != CustomerOrder.Status.ALLOCATED) throw ApiException.conflict("ORDER_NOT_READY", "Order is " + o.getStatus());
        Shipment s = new Shipment();
        s.setOrderId(o.getId());
        s.setStatus("READY_FOR_PICKUP");
        shipments.save(s);
        o.setStatus(CustomerOrder.Status.READY_FOR_PICKUP);
        events.publishEvent(new DomainEvents.OrderReadyForPickup(o.getId()));
        audit.record(me.id(), "ORDER_READY_FOR_PICKUP", "CustomerOrder", o.getId(), Map.of());
        return orderService.dto(o, l.group());
    }

    /** Staff marks it handed over (courier confirmed / collected). */
    @Transactional
    public OrderDto deliver(AuthenticatedUser me, UUID orderId) {
        Locked l = lockStaff(me, orderId);
        markDelivered(l);
        audit.record(me.id(), "ORDER_DELIVERED", "CustomerOrder", orderId, Map.of());
        return orderService.dto(l.order(), l.group());
    }

    /** The buyer confirms they received it. */
    @Transactional
    public OrderDto confirmReceipt(AuthenticatedUser me, UUID orderId) {
        Locked l = lock(orderId);
        if (!l.order().getUserId().equals(me.id())) throw ApiException.notFound("Order");
        markDelivered(l);
        return orderService.dto(l.order(), l.group());
    }

    private void markDelivered(Locked l) {
        CustomerOrder o = l.order();
        if (o.getStatus() != CustomerOrder.Status.SHIPPED && o.getStatus() != CustomerOrder.Status.READY_FOR_PICKUP) {
            throw ApiException.conflict("ORDER_NOT_IN_TRANSIT", "Order is " + o.getStatus() + "; only shipped or ready-for-pickup orders can be delivered");
        }
        Instant now = Instant.now(clock);
        o.setStatus(CustomerOrder.Status.DELIVERED);
        o.setDeliveredAt(now);
        for (Shipment s : shipments.findByOrderIdOrderByCreatedAtAsc(o.getId())) {
            if (!"DELIVERED".equals(s.getStatus())) {
                s.setStatus("DELIVERED");
                s.setDeliveredAt(now);
            }
        }
        commitments.findById(o.getCommitmentId()).ifPresent(c -> {
            if (c.getStatus() == Commitment.Status.PAID) c.setStatus(Commitment.Status.FULFILLED);
        });
        events.publishEvent(new DomainEvents.OrderDelivered(o.getId()));
        settleIfDone(l.group());
    }

    @Transactional
    public ExceptionDto reportException(AuthenticatedUser me, UUID orderId, ExceptionRequest r) {
        Locked l = lock(orderId);
        CustomerOrder o = l.order();
        if (!orderService.canView(me, o, l.group())) throw ApiException.notFound("Order");
        if (o.getStatus().isTerminal() && o.getStatus() != CustomerOrder.Status.DELIVERED) throw ApiException.conflict("ORDER_CLOSED", "Order is " + o.getStatus());
        FulfillmentException e = new FulfillmentException();
        e.setOrderId(o.getId());
        e.setGroupId(o.getGroupId());
        e.setType(r.type().name());
        e.setDescription(r.description());
        e.setReportedBy(me.id());
        exceptions.save(e);
        if (!o.getStatus().isTerminal()) o.setStatus(CustomerOrder.Status.EXCEPTION);
        return OrderDtos.dto(e);
    }

    @Transactional
    public DisputeDto openDispute(AuthenticatedUser me, UUID orderId, DisputeRequest r) {
        Locked l = lock(orderId);
        CustomerOrder o = l.order();
        if (!o.getUserId().equals(me.id())) throw ApiException.notFound("Order");
        if (o.getStatus() == CustomerOrder.Status.REFUNDED || o.getStatus() == CustomerOrder.Status.CANCELLED || o.getStatus() == CustomerOrder.Status.AWAITING_PURCHASE) {
            throw ApiException.conflict("ORDER_NOT_DISPUTABLE", "Order is " + o.getStatus());
        }
        if (disputes.findByOrderIdOrderByCreatedAtAsc(orderId).stream().anyMatch(d -> d.getStatus().equals("OPEN") || d.getStatus().equals("INVESTIGATING"))) {
            throw ApiException.conflict("DISPUTE_ALREADY_OPEN", "There is already an open dispute for this order");
        }
        Dispute d = new Dispute();
        d.setOrderId(orderId);
        d.setGroupId(o.getGroupId());
        d.setUserId(me.id());
        d.setReason(r.reason());
        return OrderDtos.dto(disputes.save(d));
    }

    // ---- admin resolution -----------------------------------------------------------------------------------------------

    @Transactional
    public ExceptionDto resolveException(AuthenticatedUser admin, UUID exceptionId, ResolveRequest r) {
        FulfillmentException e = exceptions.findById(exceptionId).orElseThrow(() -> ApiException.notFound("Exception"));
        Locked l = lock(e.getOrderId());
        if (!"OPEN".equals(e.getStatus())) throw ApiException.conflict("EXCEPTION_RESOLVED", "Exception is already resolved");
        if (r.refund()) refundOrder(l, "FULFILLMENT_EXCEPTION", "exc:" + e.getId());
        else if (l.order().getStatus() == CustomerOrder.Status.EXCEPTION) l.order().setStatus(CustomerOrder.Status.ALLOCATED);
        e.setStatus("RESOLVED");
        e.setResolvedBy(admin.id());
        e.setResolvedAt(Instant.now(clock));
        audit.record(admin.id(), "EXCEPTION_RESOLVED", "FulfillmentException", e.getId(), Map.of("refund", r.refund()));
        settleIfDone(l.group());
        return OrderDtos.dto(e);
    }

    @Transactional
    public DisputeDto resolveDispute(AuthenticatedUser admin, UUID disputeId, ResolveRequest r) {
        Dispute d = disputes.findById(disputeId).orElseThrow(() -> ApiException.notFound("Dispute"));
        Locked l = lock(d.getOrderId());
        if (!d.getStatus().equals("OPEN") && !d.getStatus().equals("INVESTIGATING")) throw ApiException.conflict("DISPUTE_RESOLVED", "Dispute is already " + d.getStatus());
        if (r.refund()) refundOrder(l, "DISPUTE", "dispute:" + d.getId());
        d.setStatus(r.refund() ? "RESOLVED_REFUND" : "RESOLVED_REJECTED");
        d.setResolution(r.note());
        d.setResolvedBy(admin.id());
        audit.record(admin.id(), "DISPUTE_RESOLVED", "Dispute", d.getId(), Map.of("refund", r.refund()));
        return OrderDtos.dto(d);
    }

    @Transactional(readOnly = true)
    public com.bulkmate.common.api.PageResponse<ExceptionDto> openExceptions(Pageable p) {
        return com.bulkmate.common.api.PageResponse.of(exceptions.findByStatus("OPEN", p), OrderDtos::dto);
    }

    @Transactional(readOnly = true)
    public com.bulkmate.common.api.PageResponse<DisputeDto> disputesByStatus(String status, Pageable p) {
        return com.bulkmate.common.api.PageResponse.of(disputes.findByStatus(status, p), OrderDtos::dto);
    }

    // ---- internals ------------------------------------------------------------------------------------------------------

    private void refundOrder(Locked l, String reason, String key) {
        CustomerOrder o = l.order();
        var intent = intents.findByCommitmentId(o.getCommitmentId()).orElseThrow();
        refunds.refund(intent, null, reason, key);
        o.setStatus(CustomerOrder.Status.REFUNDED);
    }

    private void requireDistributing(BuyingGroup g) {
        if (g.getStatus() != GroupStatus.DISTRIBUTING) throw ApiException.conflict("GROUP_NOT_DISTRIBUTING", "The group is " + g.getStatus() + "; goods have not been received yet");
    }

    private void settleIfDone(BuyingGroup g) {
        if (orders.countByGroupIdAndStatusNotIn(g.getId(), List.of(CustomerOrder.Status.DELIVERED, CustomerOrder.Status.CANCELLED, CustomerOrder.Status.REFUNDED)) == 0) {
            events.publishEvent(new InternalEvents.OrderSettled(g.getId()));
        }
    }
}
