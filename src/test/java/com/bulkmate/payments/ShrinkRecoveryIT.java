package com.bulkmate.payments;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * SHRINK_IF_REPRICED. Nobody's agreed amount changes without their explicit acceptance, and nobody is ever asked to pay more (that would be
 * a second charge, which is not implemented): a plan that would raise anyone's price falls back to refunding everyone.
 */
@TestPropertySource(properties = {"bulkmate.payments.recovery.policy=SHRINK_IF_REPRICED", "bulkmate.payments.recovery.consent-window=2h"})
class ShrinkRecoveryIT extends FlowSupport {

    @Test
    void whenNobodysAmountChanges_theGroupGoesAheadWithThoseWhoPaid() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);          // 25 + 15 units: both in the 10.00 tier, no shared cost, fee is per participant
        UUID ca = joined(a, group, 25), cb = joined(b, group, 15);
        BigDecimal agreed = at(commitment(a, ca), "/cost/total");
        payOk(a, ca);

        clock.advance(Duration.ofHours(25));
        lifecycle.processPaymentDeadlines();

        Res g = group(group);
        assertThat(g.str("status")).isEqualTo("FUNDED");
        assertThat(g.json().path("committedQuantity").asInt()).isEqualTo(25);
        assertThat(g.json().path("participantCount").asInt()).isEqualTo(1);
        assertThat(at(commitment(a, ca), "/cost/total")).as("agreed amount untouched").isEqualByComparingTo(agreed);
        assertThat(commitment(a, ca).str("status")).isEqualTo("PAID");
        assertThat(commitment(b, cb).str("status")).isEqualTo("CANCELLED");
        assertThat(api.get(b, "/api/v1/payments/intents/" + intentOf(b, cb)).str("status")).as("bob was never charged").isEqualTo("EXPIRED");
        assertThat(count("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'REMOVED_FROM_GROUP'", b.id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'GROUP_GOING_AHEAD'", a.id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM orders WHERE group_id = ?", group)).as("an order only for the participant who paid").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", group)).isZero();

        Res late = pay(b, cb, "SUCCESS");                          // bob's money turns up after he was dropped
        assertThat(late.str("result")).isEqualTo("LATE_PAYMENT_REFUNDED");
    }

    @Test
    void whenAPriceWouldRise_theGroupFailsAndEveryoneIsRefundedInsteadOfAskingForMore() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 60);          // 35 + 25 = 60 units reaches the 8.00 tier; 35 alone would be 10.00
        UUID ca = joined(a, group, 35);
        joined(b, group, 25);
        assertThat(at(commitment(a, ca), "/cost/unitPrice")).isEqualByComparingTo("8.00");
        payOk(a, ca);

        clock.advance(Duration.ofHours(25));
        lifecycle.processPaymentDeadlines();
        assertThat(group(group).str("status")).isEqualTo("FAILED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("REFUNDED");
        assertThat(count("SELECT count(*) FROM group_repricing_proposals WHERE group_id = ?", group)).isZero();
    }

    /** A decrease cannot arise from monotone tiers, so one is manufactured in the database to exercise the consent mechanics. */
    private record Setup(UUID group, UUID ca, UUID cb, TestUser a, TestUser b, BigDecimal agreed) {}

    private Setup proposalSetup() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25), cb = joined(b, group, 15);
        BigDecimal agreed = at(commitment(a, ca), "/cost/total");
        payOk(a, ca);
        jdbc.update("UPDATE commitments SET final_total = final_total + 4.00 WHERE id = ?", ca);
        clock.advance(Duration.ofHours(25));
        lifecycle.processPaymentDeadlines();
        assertThat(groupStatus(group)).as("waiting for consent").isEqualTo("PAYMENT_PENDING");
        return new Setup(group, ca, cb, a, b, agreed);
    }

    @Test
    void aProposalNeedsEveryAffectedParticipantsExplicitAcceptance() {
        Setup s = proposalSetup();
        assertThat(count("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'REPRICING_PROPOSED'", s.a().id)).isEqualTo(1);
        Res p = api.get(s.a(), "/api/v1/commitments/" + s.ca() + "/repricing");
        assertThat(p.status()).as(p.raw()).isEqualTo(200);
        assertThat(at(p, "/proposedTotal")).isEqualByComparingTo(s.agreed());
        assertThat(api.get(s.b(), "/api/v1/commitments/" + s.ca() + "/repricing").status()).as("someone else's proposal").isEqualTo(404);
        assertThat(api.post(s.b(), "/api/v1/commitments/" + s.ca() + "/repricing/accept", null).status()).isEqualTo(404);
        assertThat(groupStatus(s.group())).as("silence changes nothing").isEqualTo("PAYMENT_PENDING");

        assertThat(api.post(s.a(), "/api/v1/commitments/" + s.ca() + "/repricing/accept", null).status()).isEqualTo(204);
        assertThat(groupStatus(s.group())).isEqualTo("FUNDED");
        assertThat(at(commitment(s.a(), s.ca()), "/cost/total")).isEqualByComparingTo(s.agreed());
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ? AND r.reason = 'REPRICE_DIFFERENCE' AND r.status = 'SUCCEEDED'", s.group())).as("the difference goes back").isEqualTo(1);
        assertThat(api.post(s.a(), "/api/v1/commitments/" + s.ca() + "/repricing/accept", null).status()).as("answering twice").isEqualTo(409);
    }

    @Test
    void decliningEndsTheGroupAndRefundsEveryone() {
        Setup s = proposalSetup();
        assertThat(api.post(s.a(), "/api/v1/commitments/" + s.ca() + "/repricing/decline", null).status()).isEqualTo(204);
        assertThat(group(s.group()).str("failureReason")).isEqualTo("REPRICING_DECLINED");
        assertThat(commitment(s.a(), s.ca()).str("status")).isEqualTo("REFUNDED");
    }

    @Test
    void anUnansweredProposalExpiresIntoARefund() {
        Setup s = proposalSetup();
        clock.advance(Duration.ofHours(3));
        lifecycle.processPaymentDeadlines();
        assertThat(group(s.group()).str("failureReason")).isEqualTo("REPRICING_NOT_ACCEPTED");
        assertThat(commitment(s.a(), s.ca()).str("status")).isEqualTo("REFUNDED");
        assertThat(api.post(s.a(), "/api/v1/commitments/" + s.ca() + "/repricing/accept", null).status()).as("too late to accept").isEqualTo(409);
    }
}
