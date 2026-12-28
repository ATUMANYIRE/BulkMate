package com.bulkmate.pricing;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public final class PricingRepositories {
    private PricingRepositories() {}

    public interface PriceTierRepository extends JpaRepository<PriceTier, UUID> {
        List<PriceTier> findByGroupIdOrderByMinQuantityAsc(UUID groupId);

        List<PriceTier> findByQuoteIdOrderByMinQuantityAsc(UUID quoteId);

        List<PriceTier> findByGroupIdInOrderByMinQuantityAsc(Collection<UUID> groupIds);

        List<PriceTier> findByQuoteIdInOrderByMinQuantityAsc(Collection<UUID> quoteIds);

        @Modifying(flushAutomatically = true)
        @Query("delete from PriceTier t where t.groupId = :groupId")
        void deleteByGroupId(UUID groupId);
    }

    public interface SupplierQuoteRepository extends JpaRepository<SupplierQuote, UUID> {
        List<SupplierQuote> findByGroupIdOrderByCreatedAtDesc(UUID groupId);

        List<SupplierQuote> findBySupplierIdOrderByCreatedAtDesc(UUID supplierId);
    }
}
