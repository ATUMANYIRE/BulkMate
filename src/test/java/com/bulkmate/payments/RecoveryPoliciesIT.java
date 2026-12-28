package com.bulkmate.payments;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.TestUser;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** Default policy (ALL_OR_REFUND) with a 30-minute grace period for payments that are already in flight when the deadline passes. */
@TestPropertySource(properties = "bulkmate.payments.recovery.grace-period=30m")
class RecoveryPoliciesIT extends FlowSupport {

    private long notified(TestUser u, String type) {
        return count("SELECT count(*) FROM notifications WHERE user_id = ? AND type = ?", u.id, type);
    }

    @Test
    void aPaymentThatLandsDuringTheGracePeriodIsAccepted_andNobodyIsRefunded() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25), cb = joined(b, group, 15);
        payOk(a, ca);
        clock.advance(Duration.ofHours(24).plusMinutes(10));                  // 10 minutes past the 24 h window, inside the 30 minute grace
        lifecycle.processPaymentDeadlines();
        assertThat(groupStatus(group)).as("grace: the policy is not applied yet").isEqualTo("PAYMENT_PENDING");
        assertThat(commitment(a, ca).str("status")).isEqualTo("PAID");

        payOk(b, cb);                                                         // bob's payment was in flight; the provider confirms it now
        assertThat(groupStatus(group)).isEqualTo("FUNDED");
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", group)).isZero();
    }

    @Test
    void afterTheGracePeriodTheDefaultPolicyRefundsEveryoneAndTellsEveryone() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25), cb = joined(b, group, 15);
        payOk(a, ca);
        clock.advance(Duration.ofHours(24).plusMinutes(31));
        lifecycle.processPaymentDeadlines();

        assertThat(group(group).str("failureReason")).isEqualTo("PAYMENT_DEADLINE_MISSED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("REFUNDED");
        assertThat(commitment(b, cb).str("status")).isEqualTo("CANCELLED");
        for (TestUser u : new TestUser[]{a, b, organizer}) assertThat(notified(u, "GROUP_FAILED")).as("everyone affected is told").isEqualTo(1);
        assertThat(notified(a, "REFUND_ISSUED")).isEqualTo(1);
        lifecycle.processPaymentDeadlines();
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", group)).as("refunds are idempotent").isEqualTo(1);
    }

    @Test
    void aRefundThatCannotBeSentYetSurvivesAndFinishesLater() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25);
        joined(b, group, 15);
        payOk(a, ca);
        // the provider is "down": the refund is recorded as PENDING with its outbox event, and nothing is lost when the call fails
        simPay.injectFault(SimulatedPaymentProvider.Fault.SERVER_ERROR);
        try {
            clock.advance(Duration.ofHours(24).plusMinutes(31));
            lifecycle.processPaymentDeadlines();
            outbox.drain();
            assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ? AND r.status = 'PENDING'", group)).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'REFUND_INITIATE' AND status = 'RETRY' AND payload->>'refundId' IN (SELECT r.id::text FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.commitment_id = ?)", ca)).isEqualTo(1);
        } finally {
            simPay.injectFault(SimulatedPaymentProvider.Fault.NONE);
        }
        clock.advance(Duration.ofHours(2));                                    // past the retry backoff
        outbox.drain();
        assertThat(commitment(a, ca).str("status")).isEqualTo("REFUNDED");
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ? AND r.status = 'SUCCEEDED'", group)).isEqualTo(1);
    }
}
