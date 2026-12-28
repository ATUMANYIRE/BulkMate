package com.bulkmate.administration;

import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FraudFlagRepository extends JpaRepository<FraudFlag, UUID> {
    Page<FraudFlag> findByStatus(String status, Pageable pageable);

    long countByStatus(String status);
}
