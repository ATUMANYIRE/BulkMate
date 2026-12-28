package com.bulkmate.payments;

import static com.bulkmate.payments.PaymentIntent.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.payments.PaymentIntent.Status;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The payment state machine as a table: every legal move is listed here, every other move must be refused. */
class PaymentIntentStatusTest {
    private static final Map<Status, Set<Status>> LEGAL = Map.ofEntries(
            Map.entry(CREATED, EnumSet.of(PENDING, PROCESSING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
            Map.entry(PENDING, EnumSet.of(PROCESSING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
            Map.entry(PROCESSING, EnumSet.of(PENDING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
            Map.entry(FAILED, EnumSet.of(CREATED, PENDING, PROCESSING, SUCCEEDED, EXPIRED, CANCELLED, REQUIRES_REVIEW, REJECTED)),
            Map.entry(REQUIRES_REVIEW, EnumSet.of(CREATED, PENDING, FAILED, SUCCEEDED, EXPIRED, CANCELLED, REJECTED)),
            Map.entry(SUCCEEDED, EnumSet.of(REFUND_PENDING, PARTIALLY_REFUNDED, REFUNDED)),
            Map.entry(REFUND_PENDING, EnumSet.of(SUCCEEDED, PARTIALLY_REFUNDED, REFUNDED)),
            Map.entry(PARTIALLY_REFUNDED, EnumSet.of(REFUND_PENDING, REFUNDED)),
            Map.entry(REFUNDED, EnumSet.noneOf(Status.class)),
            Map.entry(EXPIRED, EnumSet.noneOf(Status.class)),
            Map.entry(CANCELLED, EnumSet.noneOf(Status.class)),
            Map.entry(REJECTED, EnumSet.noneOf(Status.class)));

    @Test
    @SuppressWarnings("deprecation")
    void everyMoveIsEitherListedAsLegalOrRefused() {
        for (Status from : Status.values()) {
            if (from == REQUIRES_PAYMENT) continue;           // legacy alias of PENDING, covered below
            for (Status to : Status.values()) {
                boolean legal = LEGAL.get(from).contains(to);
                assertThat(from.canMoveTo(to)).as("%s -> %s", from, to).isEqualTo(legal);
            }
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void theLegacyNameBehavesAsPending_andNothingMovesIntoIt() {
        assertThat(REQUIRES_PAYMENT.canMoveTo(SUCCEEDED)).isTrue();
        assertThat(REQUIRES_PAYMENT.acceptsPayment()).isTrue();
        for (Status from : Status.values()) assertThat(from.canMoveTo(REQUIRES_PAYMENT)).as("%s -> REQUIRES_PAYMENT", from).isFalse();
    }

    @Test
    void aPaidIntentCanNeverBecomeUnpaid_andClosedOnesStayClosed() {
        for (Status paid : EnumSet.of(SUCCEEDED, REFUND_PENDING, PARTIALLY_REFUNDED, REFUNDED)) {
            for (Status unpaid : EnumSet.of(CREATED, PENDING, PROCESSING, FAILED, EXPIRED, CANCELLED, REJECTED, REQUIRES_REVIEW)) {
                assertThat(paid.canMoveTo(unpaid)).as("%s -> %s", paid, unpaid).isFalse();
            }
            assertThat(paid.isPaid()).isTrue();
            assertThat(paid.acceptsPayment()).as("a second capture is never accepted for %s", paid).isFalse();
        }
        for (Status closed : EnumSet.of(REFUNDED, EXPIRED, CANCELLED, REJECTED)) assertThat(closed.isFinal()).isTrue();
        assertThat(SUCCEEDED.isFinal()).isFalse();
    }
}
