package com.bulkmate.groups;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public final class GroupRepositories {
    private GroupRepositories() {}

    public interface BuyingGroupRepository extends JpaRepository<BuyingGroup, UUID>, JpaSpecificationExecutor<BuyingGroup> {
        /** SELECT ... FOR UPDATE. Every code path that changes a group or its commitments takes this lock FIRST. */
        @Lock(LockModeType.PESSIMISTIC_WRITE)
        @Query("select g from BuyingGroup g where g.id = :id")
        Optional<BuyingGroup> lockById(UUID id);

        @Query("select g.id from BuyingGroup g where g.status in :statuses and g.deadline <= :now order by g.deadline")
        List<UUID> dueByDeadline(Collection<GroupStatus> statuses, Instant now);

        /** Groups whose payment deadline (plus grace, passed as {@code cutoff}) is over, or whose repricing consent window ({@code now}) is over. */
        @Query("select g.id from BuyingGroup g where g.status = com.bulkmate.groups.GroupStatus.PAYMENT_PENDING and ((g.recoveryState is null or g.recoveryState = 'WAITING') and g.paymentDeadline <= :cutoff "
                + "or g.recoveryState = 'AWAITING_CONSENT' and g.recoveryDeadline <= :now) order by g.paymentDeadline")
        List<UUID> paymentDeadlinePassed(Instant cutoff, Instant now);

        List<BuyingGroup> findBySupplierId(UUID supplierId);
    }

    public interface GroupParticipantRepository extends JpaRepository<GroupParticipant, UUID> {
        Optional<GroupParticipant> findByGroupIdAndUserId(UUID groupId, UUID userId);

        List<GroupParticipant> findByGroupIdAndStatusOrderByJoinedAtAsc(UUID groupId, String status);
    }
}
