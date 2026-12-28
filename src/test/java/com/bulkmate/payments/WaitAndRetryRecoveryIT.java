package com.bulkmate.payments;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.TestUser;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** WAIT_AND_RETRY: one bounded two-hour extension, then the default refund path. */
@TestPropertySource(properties = {"bulkmate.payments.recovery.policy=WAIT_AND_RETRY", "bulkmate.payments.recovery.extension=2h", "bulkmate.payments.recovery.max-extensions=1"})
class WaitAndRetryRecoveryIT extends FlowSupport {

    private Instant paymentDeadline(UUID group) {
        return Instant.parse(group(group).str("paymentDeadline"));
    }

    @Test
    void theDeadlineIsExtendedOnce_unpaidParticipantsAreToldAndCanStillPay() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25), cb = joined(b, group, 15);
        payOk(a, ca);
        Instant original = paymentDeadline(group);

        clock.advance(Duration.ofHours(24).plusMinutes(1));
        lifecycle.processPaymentDeadlines();
        assertThat(groupStatus(group)).as("extended, not failed").isEqualTo("PAYMENT_PENDING");
        Instant extended = paymentDeadline(group);
        assertThat(extended).isAfter(original.plus(Duration.ofHours(1)));
        assertThat(count("SELECT payment_extensions FROM buying_groups WHERE id = ?", group)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'PAYMENT_DEADLINE_EXTENDED'", b.id)).as("the unpaid participant is told").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'PAYMENT_DEADLINE_EXTENDED'", a.id)).as("the one who paid is not nagged").isZero();

        lifecycle.processPaymentDeadlines();
        assertThat(count("SELECT payment_extensions FROM buying_groups WHERE id = ?", group)).as("re-running the sweep does not extend twice").isEqualTo(1);
        assertThat(api.get(b, "/api/v1/payments/intents/" + intentOf(b, cb)).str("status")).as("still payable").isEqualTo("PENDING");

        payOk(b, cb);
        assertThat(groupStatus(group)).isEqualTo("FUNDED");
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", group)).isZero();
    }

    @Test
    void whenTheExtensionIsUsedUpTheGroupFailsAndPaidParticipantsAreRefunded() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25);
        joined(b, group, 15);
        payOk(a, ca);

        clock.advance(Duration.ofHours(24).plusMinutes(1));
        lifecycle.processPaymentDeadlines();                                       // extension 1 of 1
        assertThat(groupStatus(group)).isEqualTo("PAYMENT_PENDING");
        clock.advance(Duration.ofHours(2).plusMinutes(1));
        lifecycle.processPaymentDeadlines();                                       // none left
        assertThat(group(group).str("status")).isEqualTo("FAILED");
        assertThat(group(group).str("failureReason")).isEqualTo("PAYMENT_DEADLINE_MISSED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("REFUNDED");
        assertThat(count("SELECT payment_extensions FROM buying_groups WHERE id = ?", group)).isEqualTo(1);
    }
}
