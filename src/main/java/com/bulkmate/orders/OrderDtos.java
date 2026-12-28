package com.bulkmate.orders;

import com.bulkmate.groups.BuyingGroup;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class OrderDtos {
    private OrderDtos() {}

    public record ShipmentDto(UUID id, String carrier, String trackingNumber, String status, Instant shippedAt, Instant estimatedDelivery, Instant deliveredAt) {}

    public record ExceptionDto(UUID id, UUID orderId, String type, String description, String status, Instant createdAt, Instant resolvedAt) {}

    public record DisputeDto(UUID id, UUID orderId, String reason, String status, String resolution, Instant createdAt) {}

    public record OrderDto(UUID id, UUID groupId, String groupTitle, UUID userId, CustomerOrder.Status status, int quantity, int allocatedQuantity,
                           BigDecimal amountPaid, String currency, BuyingGroup.FulfillmentType fulfillmentType, Map<String, String> deliveryAddress,
                           String pickupLocation, Instant deliveredAt, Instant createdAt, List<ShipmentDto> shipments, List<ExceptionDto> exceptions) {}

    public record ShipRequest(@Size(max = 100) String carrier, @Size(max = 120) String trackingNumber, Instant estimatedDelivery) {}

    public record ExceptionRequest(@NotNull ExceptionType type, @Size(max = 1000) String description) {}

    public enum ExceptionType { DAMAGED, LOST, UNDELIVERABLE, OTHER }

    public record DisputeRequest(@NotBlank @Size(max = 2000) String reason) {}

    public record ResolveRequest(boolean refund, @Size(max = 1000) String note) {}

    public static ExceptionDto dto(FulfillmentException e) {
        return new ExceptionDto(e.getId(), e.getOrderId(), e.getType(), e.getDescription(), e.getStatus(), e.getCreatedAt(), e.getResolvedAt());
    }

    public static DisputeDto dto(Dispute d) {
        return new DisputeDto(d.getId(), d.getOrderId(), d.getReason(), d.getStatus(), d.getResolution(), d.getCreatedAt());
    }

    public static ShipmentDto dto(Shipment s) {
        return new ShipmentDto(s.getId(), s.getCarrier(), s.getTrackingNumber(), s.getStatus(), s.getShippedAt(), s.getEstimatedDelivery(), s.getDeliveredAt());
    }
}
