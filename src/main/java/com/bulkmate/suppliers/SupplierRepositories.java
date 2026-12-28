package com.bulkmate.suppliers;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public final class SupplierRepositories {
    private SupplierRepositories() {}

    public interface SupplierRepository extends JpaRepository<Supplier, UUID> {
        Optional<Supplier> findByUserId(UUID userId);

        Page<Supplier> findByStatus(Supplier.Status status, Pageable pageable);
    }

    public interface SupplierListingRepository extends JpaRepository<SupplierListing, UUID> {
        List<SupplierListing> findBySupplierIdOrderByCreatedAtDesc(UUID supplierId);

        Optional<SupplierListing> findBySupplierIdAndVariantId(UUID supplierId, UUID variantId);

        @Query("select l.supplierId from SupplierListing l where l.variantId = :variantId and l.active = true")
        List<UUID> activeSupplierIdsForVariant(UUID variantId);
    }

    public interface PurchaseOrderRepository extends JpaRepository<PurchaseOrder, UUID> {
        @Lock(LockModeType.PESSIMISTIC_WRITE)
        @Query("select p from PurchaseOrder p where p.id = :id")
        Optional<PurchaseOrder> lockById(UUID id);

        List<PurchaseOrder> findByGroupIdOrderByCreatedAtDesc(UUID groupId);

        Page<PurchaseOrder> findBySupplierIdOrderByCreatedAtDesc(UUID supplierId, Pageable pageable);

        @Query("select p from PurchaseOrder p where p.groupId = :groupId and p.status in (com.bulkmate.suppliers.PurchaseOrder.Status.DRAFT, com.bulkmate.suppliers.PurchaseOrder.Status.SUBMITTED, com.bulkmate.suppliers.PurchaseOrder.Status.PURCHASED)")
        Optional<PurchaseOrder> liveForGroup(UUID groupId);
    }
}
