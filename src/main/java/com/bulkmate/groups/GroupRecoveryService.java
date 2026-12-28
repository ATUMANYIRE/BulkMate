package com.bulkmate.groups;

import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.pricing.PricingRepositories.SupplierQuoteRepository;
import com.bulkmate.pricing.PricingService;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Decisions and data for what happens when a group's payment deadline passes with unpaid participants. It never changes the group's STATUS
 * (only {@link GroupLifecycleService} does) and never charges or refunds anyone: it computes plans and records consent.
 *
 * <p>Rules: nobody's agreed amount changes without their explicit acceptance; no plan ever asks anyone to pay more (that would be a second
 * charge), so a re-pricing that would raise anyone's amount is infeasible and the group falls back to refunding everyone.
 */
@Service
@RequiredArgsConstructor
public class GroupRecoveryService {
    public enum Policy { ALL_OR_REFUND, SHRINK_IF_REPRICED, WAIT_AND_RETRY }

    public enum Plan { INFEASIBLE, IMMEDIATE, CONSENT }

    public record Share(UUID commitmentId, UUID userId, int quantity, BigDecimal oldTotal, BigDecimal newTotal, BigDecimal goods, BigDecimal shared, BigDecimal fee) {
        public boolean changes() {
            return newTotal.compareTo(oldTotal) != 0;
        }
    }

    public record ShrinkPlan(Plan plan, String reason, BigDecimal unitPrice, int quantity, List<Share> shares) {
        static ShrinkPlan infeasible(String reason) {
            return new ShrinkPlan(Plan.INFEASIBLE, reason, null, 0, List.of());
        }
    }

    public record Proposal(UUID commitmentId, UUID groupId, BigDecimal oldTotal, BigDecimal newTotal, BigDecimal newUnitPrice, String currency, String status, Instant respondBy) {}

    private final BulkMateProperties props;
    private final CommitmentRepository commitments;
    private final GroupPricingService groupPricing;
    private final PricingService pricing;
    private final SupplierQuoteRepository quotes;
    private final JdbcTemplate jdbc;

    public Policy policy() {
        try {
            return Policy.valueOf(props.payments().recovery().policy().trim().toUpperCase());
        } catch (RuntimeException e) {
            return Policy.ALL_OR_REFUND;       // an unknown value never turns into something less safe than refunding
        }
    }

    public boolean canExtend(BuyingGroup g) {
        return g.getPaymentExtensions() < props.payments().recovery().maxExtensions();
    }

    /** WAIT_AND_RETRY: one more bounded extension. Returns the new deadline; the caller moves the intents' expiry and notifies. */
    public Instant extend(BuyingGroup g, Instant now) {
        Instant base = g.getPaymentDeadline().isAfter(now) ? g.getPaymentDeadline() : now;
        Instant next = base.plus(props.payments().recovery().extension());
        g.setPaymentDeadline(next);
        g.setPaymentExtensions(g.getPaymentExtensions() + 1);
        g.setRecoveryState("WAITING");
        return next;
    }

    /** What would the group look like if only the participants who already paid remained? */
    @Transactional(propagation = Propagation.MANDATORY)
    public ShrinkPlan planShrink(BuyingGroup g) {
        List<Commitment> paid = commitments.findByGroupIdAndStatusInOrderByCreatedAtAscIdAsc(g.getId(), List.of(Commitment.Status.PAID));
        if (paid.isEmpty()) return ShrinkPlan.infeasible("NOBODY_PAID");
        if (paid.size() < g.getMinParticipants()) return ShrinkPlan.infeasible("BELOW_MIN_PARTICIPANTS");
        int qty = paid.stream().mapToInt(Commitment::getQuantity).sum();
        if (g.getAcceptedQuoteId() != null && qty < quotes.findById(g.getAcceptedQuoteId()).orElseThrow().getMinOrderQuantity()) return ShrinkPlan.infeasible("BELOW_QUOTE_MINIMUM");
        BigDecimal unit = PricingService.unitPriceFor(groupPricing.activeTiers(g), qty);
        var costs = pricing.finalize(g.getCurrency(), unit, groupPricing.sharedCost(g), paid.stream().map(c -> new PricingService.Line(c.getId(), c.getQuantity())).toList());
        List<Share> shares = new ArrayList<>();
        boolean anyChange = false;
        for (int i = 0; i < paid.size(); i++) {
            Commitment c = paid.get(i);
            var k = costs.get(i);
            Share s = new Share(c.getId(), c.getUserId(), c.getQuantity(), c.getFinalTotal(), k.total(), k.goodsTotal(), k.sharedCostShare(), k.platformFee());
            if (s.newTotal().compareTo(s.oldTotal()) > 0) return ShrinkPlan.infeasible("WOULD_RAISE_A_PRICE");      // would need a second charge
            anyChange |= s.changes();
            shares.add(s);
        }
        return new ShrinkPlan(anyChange ? Plan.CONSENT : Plan.IMMEDIATE, null, unit, qty, shares);
    }

    /** Stores one proposal per participant whose amount would change, and opens the consent window. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Instant propose(BuyingGroup g, ShrinkPlan plan, Instant now) {
        Instant respondBy = now.plus(props.payments().recovery().consentWindow());
        for (Share s : plan.shares()) {
            if (!s.changes()) continue;
            jdbc.update("INSERT INTO group_repricing_proposals (id, group_id, commitment_id, user_id, old_total, new_total, new_unit_price, new_goods, new_shared, new_fee, currency) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (group_id, commitment_id) DO NOTHING", UUID.randomUUID(), g.getId(), s.commitmentId(), s.userId(), s.oldTotal(),
                    s.newTotal(), plan.unitPrice(), s.goods(), s.shared(), s.fee(), g.getCurrency());
        }
        g.setRecoveryState("AWAITING_CONSENT");
        g.setRecoveryDeadline(respondBy);
        return respondBy;
    }

    /** Records an answer. Returns true when every affected participant has now accepted. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean respond(UUID groupId, UUID commitmentId, boolean accept, Instant now) {
        int n = jdbc.update("UPDATE group_repricing_proposals SET status = ?, responded_at = ? WHERE group_id = ? AND commitment_id = ? AND status = 'PENDING'",
                accept ? "ACCEPTED" : "DECLINED", Timestamp.from(now), groupId, commitmentId);
        if (n == 0) throw com.bulkmate.common.api.ApiException.conflict("NO_OPEN_PROPOSAL", "There is nothing to answer for this commitment");
        return accept && jdbc.queryForObject("SELECT count(*) FROM group_repricing_proposals WHERE group_id = ? AND status <> 'ACCEPTED'", Long.class, groupId) == 0;
    }

    /** True if every share that changes has an ACCEPTED proposal for exactly that amount. */
    public boolean consented(UUID groupId, ShrinkPlan plan) {
        Map<UUID, BigDecimal> accepted = new java.util.HashMap<>();
        jdbc.query("SELECT commitment_id, new_total FROM group_repricing_proposals WHERE group_id = ? AND status = 'ACCEPTED'", rs -> {
            accepted.put(rs.getObject(1, UUID.class), rs.getBigDecimal(2));
        }, groupId);
        return plan.shares().stream().filter(Share::changes).allMatch(s -> accepted.get(s.commitmentId()) != null && accepted.get(s.commitmentId()).compareTo(s.newTotal()) == 0);
    }

    public java.util.Optional<Proposal> proposalFor(UUID commitmentId, Instant respondBy) {
        return jdbc.query("SELECT commitment_id, group_id, old_total, new_total, new_unit_price, currency, status FROM group_repricing_proposals WHERE commitment_id = ?",
                (rs, i) -> new Proposal(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getString(6), rs.getString(7), respondBy),
                commitmentId).stream().findFirst();
    }
}
