package com.bulkmate.productmatching;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProductMatchCandidateRepository extends JpaRepository<ProductMatchCandidate, UUID> {
    List<ProductMatchCandidate> findBySourceVariantIdOrCandidateVariantIdOrderByConfidenceDesc(UUID source, UUID candidate);

    List<ProductMatchCandidate> findBySourceVariantIdAndStatusOrderByConfidenceDesc(UUID source, ProductMatchCandidate.Status status);

    boolean existsBySourceVariantIdAndCandidateVariantId(UUID source, UUID candidate);
}
