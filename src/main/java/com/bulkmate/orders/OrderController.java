package com.bulkmate.orders;

import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.orders.OrderDtos.*;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrderController {
    private final OrderService orders;
    private final FulfillmentService fulfillment;

    @GetMapping("/orders")
    public PageResponse<OrderDto> mine(@AuthenticationPrincipal AuthenticatedUser me, Pageable p) {
        return orders.mine(me.id(), SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    @GetMapping("/orders/{id}")
    public OrderDto get(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return orders.get(me, id);
    }

    @GetMapping("/groups/{groupId}/orders")
    public PageResponse<OrderDto> forGroup(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID groupId, Pageable p) {
        return orders.forGroup(me, groupId, SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by("createdAt")));
    }

    @PostMapping("/orders/{id}/ship")
    public OrderDto ship(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody(required = false) ShipRequest r) {
        return fulfillment.ship(me, id, r);
    }

    @PostMapping("/orders/{id}/ready-for-pickup")
    public OrderDto ready(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return fulfillment.readyForPickup(me, id);
    }

    @PostMapping("/orders/{id}/deliver")
    public OrderDto deliver(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return fulfillment.deliver(me, id);
    }

    @PostMapping("/orders/{id}/confirm-receipt")
    public OrderDto confirm(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return fulfillment.confirmReceipt(me, id);
    }

    @PostMapping("/orders/{id}/exceptions")
    @ResponseStatus(HttpStatus.CREATED)
    public ExceptionDto exception(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody ExceptionRequest r) {
        return fulfillment.reportException(me, id, r);
    }

    @PostMapping("/orders/{id}/disputes")
    @ResponseStatus(HttpStatus.CREATED)
    public DisputeDto dispute(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody DisputeRequest r) {
        return fulfillment.openDispute(me, id, r);
    }
}
