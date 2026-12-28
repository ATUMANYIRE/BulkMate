package com.bulkmate.orders;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public final class OrderRepositories {
    private OrderRepositories() {}

    public interface OrderRepository extends JpaRepository<CustomerOrder, UUID> {
        List<CustomerOrder> findByGroupIdOrderByCreatedAtAscIdAsc(UUID groupId);

        Page<CustomerOrder> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

        Page<CustomerOrder> findByGroupId(UUID groupId, Pageable pageable);

        Optional<CustomerOrder> findByCommitmentId(UUID commitmentId);

        @Lock(LockModeType.PESSIMISTIC_WRITE)
        @Query("select o from CustomerOrder o where o.id = :id")
        Optional<CustomerOrder> lockById(UUID id);

        long countByGroupIdAndStatusNotIn(UUID groupId, Collection<CustomerOrder.Status> statuses);
    }

    public interface OrderAllocationRepository extends JpaRepository<OrderAllocation, UUID> {
        List<OrderAllocation> findByPurchaseOrderId(UUID purchaseOrderId);

        @Query("select coalesce(sum(a.quantity), 0) from OrderAllocation a where a.purchaseOrderId = :poId")
        long allocatedFor(UUID poId);
    }

    public interface ShipmentRepository extends JpaRepository<Shipment, UUID> {
        List<Shipment> findByOrderIdOrderByCreatedAtAsc(UUID orderId);

        List<Shipment> findByOrderIdInOrderByCreatedAtAsc(java.util.Collection<UUID> orderIds);
    }

    public interface FulfillmentExceptionRepository extends JpaRepository<FulfillmentException, UUID> {
        List<FulfillmentException> findByOrderIdOrderByCreatedAtAsc(UUID orderId);

        List<FulfillmentException> findByOrderIdInOrderByCreatedAtAsc(java.util.Collection<UUID> orderIds);

        Page<FulfillmentException> findByStatus(String status, Pageable pageable);
    }

    public interface DisputeRepository extends JpaRepository<Dispute, UUID> {
        List<Dispute> findByOrderIdOrderByCreatedAtAsc(UUID orderId);

        Page<Dispute> findByStatus(String status, Pageable pageable);
    }
}
