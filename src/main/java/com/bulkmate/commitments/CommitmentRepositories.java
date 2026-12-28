package com.bulkmate.commitments;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public final class CommitmentRepositories {
    private CommitmentRepositories() {}

    public interface CommitmentRepository extends JpaRepository<Commitment, UUID> {
        List<Commitment> findByGroupIdAndStatusInOrderByCreatedAtAscIdAsc(UUID groupId, Collection<Commitment.Status> statuses);

        List<Commitment> findByGroupIdOrderByCreatedAtAscIdAsc(UUID groupId);

        long countByGroupIdAndStatus(UUID groupId, Commitment.Status status);

        Optional<Commitment> findFirstByGroupIdAndUserIdAndStatusIn(UUID groupId, UUID userId, Collection<Commitment.Status> statuses);

        Page<Commitment> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

        @Query("select coalesce(sum(c.quantity), 0) from Commitment c where c.groupId = :groupId and c.status = com.bulkmate.commitments.Commitment.Status.ACTIVE")
        long activeQuantity(UUID groupId);

        @Query("select count(c) from Commitment c where c.groupId = :groupId and c.status = com.bulkmate.commitments.Commitment.Status.ACTIVE")
        long activeCount(UUID groupId);

        /** Keeps non-binding estimates in step with the current tier; one statement regardless of group size. */
        @Modifying(flushAutomatically = true, clearAutomatically = true)
        @Query(value = "UPDATE commitments SET estimated_unit_price = :unit, estimated_total = ROUND(:unit * quantity, :scale), updated_at = now() "
                + "WHERE group_id = :groupId AND status = 'ACTIVE'", nativeQuery = true)
        void refreshEstimates(UUID groupId, java.math.BigDecimal unit, int scale);
    }

    public interface CommitmentEventRepository extends JpaRepository<CommitmentEvent, UUID> {
        List<CommitmentEvent> findByCommitmentIdOrderByCreatedAtAsc(UUID commitmentId);
    }
}
