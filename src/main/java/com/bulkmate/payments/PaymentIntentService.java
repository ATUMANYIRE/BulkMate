package com.bulkmate.payments;

import com.bulkmate.commitments.Commitment;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.common.settings.PlatformSettingsService;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.market.MsisdnNormalizer;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxPayloads.PaymentInitiate;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.PaymentRepositories.PaymentTransactionRepository;
import com.bulkmate.payments.PaymentRepositories.RefundRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creating a payment request never calls a provider: the intent is stored as CREATED and a PAYMENT_INITIATE outbox event is committed
 * with it. The worker then talks to the provider with no transaction (and no group lock) held.
 */
@Service
@RequiredArgsConstructor
public class PaymentIntentService {
    private final PaymentIntentRepository intents;
    private final PaymentTransactionRepository transactions;
    private final RefundRepository refunds;
    private final PaymentProviders providers;
    private final PaymentStateService states;
    private final BuyingGroupRepository groups;
    private final OutboxService outbox;
    private final MsisdnNormalizer msisdn;
    private final PlatformSettingsService settings;
    private final AuditService audit;
    private final BulkMateProperties props;
    private final PaymentAttempts attempts;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    /** Called by the group lock, never before: payment is requested only for commitments of a locked group. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent request(Commitment c, String description, Instant expiresAt) {
        PaymentProvider p = providers.active();
        PaymentIntent i = new PaymentIntent();
        i.setCommitmentId(c.getId());
        i.setGroupId(c.getGroupId());
        i.setUserId(c.getUserId());
        i.setProviderCode(p.code());
        i.setAmount(c.getFinalTotal());
        i.setCurrency(c.getCurrency());
        i.setIdempotencyKey("pi:" + c.getId());
        i.setExpiresAt(expiresAt);
        i.setSimulated(p.simulated());
        i = intents.saveAndFlush(i);
        states.created(i, "GROUP_LOCKED");
        // mobile money needs the participant to say which wallet to charge; card-style providers can start straight away
        if (!p.requiresPayerDetails()) {
            outbox.enqueue(OutboxEventType.PAYMENT_INITIATE, "PaymentIntent", i.getId(), new PaymentInitiate(i.getId(), 1), "pay.init:" + i.getId() + ":1");
        }
        events.publishEvent(new DomainEvents.PaymentRequested(i.getId(), i.getUserId(), i.getGroupId(), i.getAmount(), i.getCurrency(), expiresAt));
        return i;
    }

    public record PayRequest(String msisdn, String network) {}

    /**
     * The participant's explicit decision to pay (or to try again after a failed attempt). This is the only way a second collection request
     * is ever made for the same payment: nothing retries a charge on its own.
     */
    @Transactional
    public IntentDto startPayment(AuthenticatedUser me, UUID id, PayRequest r) {
        PaymentIntent peek = owned(me, id);
        BuyingGroup g = groups.lockById(peek.getGroupId()).orElseThrow();            // lock order: group first
        PaymentIntent i = intents.lockById(id).orElseThrow();
        if (g.getStatus() != GroupStatus.PAYMENT_PENDING || !Instant.now(clock).isBefore(i.getExpiresAt())) {
            throw ApiException.conflict("PAYMENT_WINDOW_CLOSED", "The payment window for this group has closed");
        }
        if (i.getStatus() != PaymentIntent.Status.CREATED && i.getStatus() != PaymentIntent.Status.FAILED) {
            throw ApiException.conflict("PAYMENT_NOT_STARTABLE", "A payment that is " + i.getStatus() + " cannot be started");
        }
        PaymentProvider p = providers.byCode(i.getProviderCode());
        if (p.requiresPayerDetails()) {
            var m = msisdn.normalize(r == null ? null : r.msisdn());
            String network = r == null || r.network() == null || r.network().isBlank() ? m.networkHint() : r.network().trim().toUpperCase();
            if (network == null || !p.supportedNetworks().contains(network) || !props.market().paymentNetworks().contains(network)) {
                throw ApiException.badRequest("UNSUPPORTED_NETWORK", "Choose one of: " + p.supportedNetworks());
            }
            i.setPayerMsisdn(m.e164());
            i.setPayerNetwork(network);
        }
        int next = i.getStatus() == PaymentIntent.Status.FAILED ? i.getAttempt() + 1 : i.getAttempt();
        if (next > settings.integer("payments.max_attempts", 5)) {
            throw ApiException.conflict("TOO_MANY_PAYMENT_ATTEMPTS", "The maximum number of payment attempts has been reached; contact support");
        }
        if (i.getStatus() == PaymentIntent.Status.FAILED) {
            i.setAttempt(next);
            i.setCheckoutUrl(null);
            states.transition(i, PaymentIntent.Status.CREATED, "PARTICIPANT_RETRY", me.id());
        }
        outbox.enqueue(OutboxEventType.PAYMENT_INITIATE, "PaymentIntent", i.getId(), new PaymentInitiate(i.getId(), next), "pay.init:" + i.getId() + ":" + next);
        audit.record(me.id(), "PAYMENT_STARTED", "PaymentIntent", i.getId(), Map.of("attempt", next));
        return dto(i);
    }

    /** Group failed/cancelled or the payment window closed: unpaid intents can no longer be paid. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closeUnpaid(UUID groupId, PaymentIntent.Status closedAs) {
        for (PaymentIntent i : intents.findByGroupId(groupId)) {
            if (i.getStatus().isOutstanding()) {
                states.transition(i, closedAs, "GROUP_" + closedAs);
                attempts.closeOpen(i.getId());
            }
        }
    }

    /** WAIT_AND_RETRY: gives every intent that is still waiting for money the new deadline. Returns the users concerned. Group lock held by the caller. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> extendOutstanding(UUID groupId, Instant newExpiry) {
        List<UUID> users = new ArrayList<>();
        for (PaymentIntent i : intents.findByGroupId(groupId)) {
            if (i.getStatus().isOutstanding()) {
                i.setExpiresAt(newExpiry);
                users.add(i.getUserId());
            }
        }
        return users;
    }

    @Transactional(readOnly = true)
    public PageResponse<IntentDto> mine(UUID userId, Pageable p) {
        return PageResponse.of(intents.findByUserIdOrderByCreatedAtDesc(userId, p), PaymentIntentService::dto);
    }

    @Transactional(readOnly = true)
    public IntentDto get(AuthenticatedUser me, UUID id) {
        return dto(owned(me, id));
    }

    @Transactional(readOnly = true)
    public List<RefundDto> refundsOf(AuthenticatedUser me, UUID id) {
        owned(me, id);
        return refunds.findByIntentIdOrderByCreatedAtAsc(id).stream().map(PaymentIntentService::dto).toList();
    }

    @Transactional(readOnly = true)
    public List<TransactionDto> transactionsOf(AuthenticatedUser me, UUID id) {
        owned(me, id);
        return transactions.findByIntentIdOrderByCreatedAtAsc(id).stream().map(t -> new TransactionDto(t.getId(), t.getProviderTransactionId(),
                t.getAmount(), t.getCurrency(), t.getStatus(), t.getFailureCode(), t.isSimulated(), t.getCreatedAt())).toList();
    }

    public PaymentIntent owned(AuthenticatedUser me, UUID id) {
        PaymentIntent i = intents.findById(id).orElseThrow(() -> ApiException.notFound("Payment"));
        if (!i.getUserId().equals(me.id()) && !me.isAdmin()) throw ApiException.notFound("Payment");
        return i;
    }

    public record IntentDto(UUID id, UUID commitmentId, UUID groupId, BigDecimal amount, String currency, PaymentIntent.Status status,
                            String provider, boolean simulated, String checkoutUrl, Instant expiresAt, Instant paidAt, int failureCount,
                            String lastFailureCode, int attempt, String payerNetwork, String payerPhone) {}

    public record RefundDto(UUID id, UUID intentId, BigDecimal amount, String currency, String reason, String status, boolean simulated,
                            String failureMessage, Instant createdAt) {}

    public record TransactionDto(UUID id, String providerTransactionId, BigDecimal amount, String currency, String status, String failureCode,
                                 boolean simulated, Instant createdAt) {}

    public static IntentDto dto(PaymentIntent i) {
        return new IntentDto(i.getId(), i.getCommitmentId(), i.getGroupId(), i.getAmount(), i.getCurrency(), i.getStatus(), i.getProviderCode(),
                i.isSimulated(), i.getCheckoutUrl(), i.getExpiresAt(), i.getPaidAt(), i.getFailureCount(), i.getLastFailureCode(), i.getAttempt(),
                i.getPayerNetwork(), mask(i.getPayerMsisdn()));
    }

    /** "+250788123456" -> "+2507*****456": enough for the owner to recognise it, not enough to use it. */
    static String mask(String msisdn) {
        if (msisdn == null || msisdn.length() < 8) return msisdn == null ? null : "***";
        return msisdn.substring(0, 5) + "*".repeat(msisdn.length() - 8) + msisdn.substring(msisdn.length() - 3);
    }

    public static RefundDto dto(Refund r) {
        return new RefundDto(r.getId(), r.getIntentId(), r.getAmount(), r.getCurrency(), r.getReason(), r.getStatus(), r.isSimulated(),
                r.getFailureMessage(), r.getCreatedAt());
    }
}
