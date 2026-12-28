package com.bulkmate.orders;

import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.orders.OrderDtos.*;
import com.bulkmate.orders.OrderRepositories.*;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OrderService {
    private final OrderRepository orders;
    private final ShipmentRepository shipments;
    private final FulfillmentExceptionRepository exceptions;
    private final CommitmentRepository commitments;
    private final BuyingGroupRepository groups;
    private final SupplierRepository suppliers;

    /** The provider confirmed a full refund: an order that was parked as an exception while the refund was in flight is now closed as refunded. */
    @org.springframework.context.event.EventListener
    public void onIntentRefunded(com.bulkmate.common.events.InternalEvents.IntentRefunded e) {
        orders.findByCommitmentId(e.commitmentId()).ifPresent(o -> {
            if (!o.getStatus().isTerminal()) o.setStatus(CustomerOrder.Status.REFUNDED);
        });
    }

    /** One order per paid commitment, created the moment a group is fully funded. Group lock held by the caller. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<CustomerOrder> createForGroup(BuyingGroup g) {
        return commitments.findByGroupIdAndStatusInOrderByCreatedAtAscIdAsc(g.getId(), List.of(Commitment.Status.PAID)).stream().map(c -> {
            CustomerOrder o = new CustomerOrder();
            o.setGroupId(g.getId());
            o.setUserId(c.getUserId());
            o.setCommitmentId(c.getId());
            o.setQuantity(c.getQuantity());
            o.setAmountPaid(c.getFinalTotal());
            o.setCurrency(c.getCurrency());
            o.setFulfillmentType(g.getFulfillmentType());
            o.setDeliveryAddress(c.getDeliveryAddress());
            o.setPickupLocation(g.getPickupLocation());
            return orders.save(o);
        }).toList();
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderDto> mine(UUID userId, Pageable p) {
        var page = orders.findByUserIdOrderByCreatedAtDesc(userId, p);
        Map<UUID, BuyingGroup> gs = groups.findAllById(page.getContent().stream().map(CustomerOrder::getGroupId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(BuyingGroup::getId, x -> x));
        var kids = children(page.getContent());
        return PageResponse.of(page, o -> dto(o, gs.get(o.getGroupId()), kids));
    }

    @Transactional(readOnly = true)
    public OrderDto get(AuthenticatedUser me, UUID id) {
        CustomerOrder o = orders.findById(id).orElseThrow(() -> ApiException.notFound("Order"));
        BuyingGroup g = groups.findById(o.getGroupId()).orElseThrow();
        if (!canView(me, o, g)) throw ApiException.notFound("Order");
        return dto(o, g);
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderDto> forGroup(AuthenticatedUser me, UUID groupId, Pageable p) {
        BuyingGroup g = groups.findById(groupId).orElseThrow(() -> ApiException.notFound("Group"));
        if (!isStaff(me, g)) throw ApiException.notFound("Group");
        var page = orders.findByGroupId(groupId, p);
        var kids = children(page.getContent());
        return PageResponse.of(page, o -> dto(o, g, kids));
    }

    /** Staff = the people running this particular purchase: its organizer, its supplier, administrators. */
    public boolean isStaff(AuthenticatedUser me, BuyingGroup g) {
        if (me.isAdmin() || g.getOrganizerId().equals(me.id())) return true;
        return g.getSupplierId() != null && suppliers.findById(g.getSupplierId()).map(s -> s.getUserId().equals(me.id())).orElse(false);
    }

    boolean canView(AuthenticatedUser me, CustomerOrder o, BuyingGroup g) {
        return o.getUserId().equals(me.id()) || isStaff(me, g);
    }

    /** Shipments and exceptions of a page of orders, two queries in total. */
    private record Children(Map<UUID, List<Shipment>> shipments, Map<UUID, List<FulfillmentException>> exceptions) {}

    private Children children(List<CustomerOrder> page) {
        List<UUID> ids = page.stream().map(CustomerOrder::getId).toList();
        if (ids.isEmpty()) return new Children(Map.of(), Map.of());
        return new Children(shipments.findByOrderIdInOrderByCreatedAtAsc(ids).stream().collect(Collectors.groupingBy(Shipment::getOrderId)),
                exceptions.findByOrderIdInOrderByCreatedAtAsc(ids).stream().collect(Collectors.groupingBy(FulfillmentException::getOrderId)));
    }

    OrderDto dto(CustomerOrder o, BuyingGroup g) {
        return dto(o, g, new Children(Map.of(o.getId(), shipments.findByOrderIdOrderByCreatedAtAsc(o.getId())), Map.of(o.getId(), exceptions.findByOrderIdOrderByCreatedAtAsc(o.getId()))));
    }

    private OrderDto dto(CustomerOrder o, BuyingGroup g, Children kids) {
        return new OrderDto(o.getId(), o.getGroupId(), g == null ? null : g.getTitle(), o.getUserId(), o.getStatus(), o.getQuantity(), o.getAllocatedQuantity(),
                o.getAmountPaid(), o.getCurrency(), o.getFulfillmentType(), o.getDeliveryAddress(), o.getPickupLocation(), o.getDeliveredAt(), o.getCreatedAt(),
                kids.shipments().getOrDefault(o.getId(), List.of()).stream().map(OrderDtos::dto).toList(),
                kids.exceptions().getOrDefault(o.getId(), List.of()).stream().map(OrderDtos::dto).toList());
    }
}
