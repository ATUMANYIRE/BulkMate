package com.bulkmate.payments;

import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public final class PaymentRepositories {
    private PaymentRepositories() {}

    public interface PaymentIntentRepository extends JpaRepository<PaymentIntent, UUID> {
        Optional<PaymentIntent> findByProviderReference(String reference);

        Optional<PaymentIntent> findByCommitmentId(UUID commitmentId);

        List<PaymentIntent> findByCommitmentIdIn(java.util.Collection<UUID> commitmentIds);

        Optional<PaymentIntent> findByIdempotencyKey(String key);

        Page<PaymentIntent> findByStatus(PaymentIntent.Status status, Pageable pageable);

        List<PaymentIntent> findByGroupId(UUID groupId);

        Page<PaymentIntent> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

        @Lock(LockModeType.PESSIMISTIC_WRITE)
        @Query("select i from PaymentIntent i where i.id = :id")
        Optional<PaymentIntent> lockById(UUID id);

        /** Intents a provider has been asked about but that are not paid: a callback may have been missed. CREATED ones have no provider reference yet. */
        @Query("select i from PaymentIntent i where i.status in (com.bulkmate.payments.PaymentIntent.Status.PENDING, com.bulkmate.payments.PaymentIntent.Status.PROCESSING, "
                + "com.bulkmate.payments.PaymentIntent.Status.FAILED, com.bulkmate.payments.PaymentIntent.Status.REQUIRES_PAYMENT) and i.providerReference is not null "
                + "and i.createdAt <= :olderThan and (i.createdAt > :afterTs or (i.createdAt = :afterTs and i.id > :afterId)) order by i.createdAt, i.id")
        List<PaymentIntent> staleUnpaid(Instant olderThan, Instant afterTs, UUID afterId, Pageable page);

        long countByGroupIdAndStatus(UUID groupId, PaymentIntent.Status status);

        long countByGroupId(UUID groupId);

        @Query("select coalesce(sum(i.amount), 0) from PaymentIntent i where i.status in :statuses and i.currency = :currency")
        BigDecimal volume(Collection<PaymentIntent.Status> statuses, String currency);
    }

    public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {
        Optional<PaymentTransaction> findFirstByIntentIdAndStatusOrderByCreatedAtAsc(UUID intentId, String status);

        List<PaymentTransaction> findByIntentIdOrderByCreatedAtAsc(UUID intentId);

        boolean existsByProviderCodeAndProviderTransactionId(String providerCode, String txId);
    }

    public interface RefundRepository extends JpaRepository<Refund, UUID> {
        Optional<Refund> findByIdempotencyKey(String key);

        List<Refund> findByIntentIdOrderByCreatedAtAsc(UUID intentId);

        Page<Refund> findByStatus(String status, Pageable pageable);

        /** Refund capacity in use: refunds that succeeded or are in flight. */
        @Query("select coalesce(sum(r.amount), 0) from Refund r where r.transactionId = :transactionId and r.status <> 'FAILED'")
        BigDecimal activeRefunded(UUID transactionId);

        @Query("select coalesce(sum(r.amount), 0) from Refund r where r.transactionId = :transactionId and r.status = :status")
        BigDecimal sumByStatus(UUID transactionId, String status);

        @Lock(LockModeType.PESSIMISTIC_WRITE)
        @Query("select r from Refund r where r.id = :id")
        Optional<Refund> lockById(UUID id);
    }
}
