package com.bulkmate.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.payments.SimulatedPaymentProvider.Fault;
import com.bulkmate.suppliers.SimulatedSupplierProvider.Mode;
import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Failure injection against the simulated provider and supplier only (no real network, no real money). Each test makes one outside
 * dependency fail the way a real one does, and checks that nothing is lost, nothing is done twice, and the work finishes once it recovers.
 */
class FailureInjectionIT extends FlowSupport {
    @Autowired com.bulkmate.common.config.BulkMateProperties props;

    @AfterEach
    void healTheWorld() {
        simPay.injectFault(Fault.NONE);
    }

    private Map<String, Object> event(String type, Object aggregate) {
        return jdbc.queryForMap("SELECT status, attempts, last_error FROM outbox_events WHERE event_type = ? AND aggregate_id = ?", type, aggregate.toString());
    }

    @Test
    void everyKindOfProviderFailureWhileStartingAPayment_isRetriedUntilTheProviderRecovers() {
        for (Fault fault : new Fault[]{Fault.TIMEOUT, Fault.SERVER_ERROR, Fault.RATE_LIMITED, Fault.DNS_FAILURE}) {
            TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
            UUID group = openGroup(organizer, variant(), 5);
            simPay.injectFault(fault);
            UUID commitment = joined(a, group, 5);                         // the group locks; the payment request is queued and the provider call fails
            UUID intent = intentOf(a, commitment);

            assertThat(groupStatus(group)).as("%s: the join itself succeeded; the provider outage is not the participant's problem", fault).isEqualTo("PAYMENT_PENDING");
            assertThat(jdbc.queryForObject("SELECT status FROM payment_intents WHERE id = ?", String.class, intent)).as(fault.name()).isEqualTo("CREATED");
            Map<String, Object> e = event("PAYMENT_INITIATE", intent);
            assertThat(e.get("status")).as(fault.name()).isEqualTo("RETRY");
            assertThat(e.get("last_error")).as("the failure is classified, not just logged").isIn("PROVIDER_TIMEOUT", "PROVIDER_5XX", "PROVIDER_RATE_LIMITED", "PROVIDER_UNREACHABLE");

            simPay.injectFault(Fault.NONE);
            clock.advance(Duration.ofMinutes(20));                         // past the backoff
            outbox.drain();
            assertThat(jdbc.queryForObject("SELECT status FROM payment_intents WHERE id = ?", String.class, intent)).as(fault.name()).isEqualTo("PENDING");
            assertThat(event("PAYMENT_INITIATE", intent).get("status")).isEqualTo("COMPLETED");
            payOk(a, commitment);
            assertThat(groupStatus(group)).isEqualTo("FUNDED");
            assertThat(count("SELECT count(*) FROM payment_attempts WHERE intent_id = ?", intent)).as("one attempt, retried, not several payments").isEqualTo(1);
        }
    }

    @Test
    void aRefundTheProviderRefusesOutright_isRecordedFailed_surfacedToAdmins_andCanBeRetried() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob"), admin = admin();
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25);
        joined(b, group, 15);
        payOk(a, ca);
        BigDecimal paid = at(commitment(a, ca), "/cost/total");

        simPay.injectFault(Fault.REJECTED);
        clock.advance(Duration.ofHours(25));
        lifecycle.processPaymentDeadlines();                               // bob never paid: the group fails and alice must be refunded
        outbox.drain();
        UUID refund = jdbc.queryForObject("SELECT r.id FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", UUID.class, group);
        assertThat(jdbc.queryForObject("SELECT status FROM refunds WHERE id = ?", String.class, refund)).isEqualTo("FAILED");
        assertThat(commitment(a, ca).str("status")).as("the participant is not told it worked when it did not").isNotEqualTo("REFUNDED");
        assertThat(api.post(admin, "/api/v1/admin/reconciliation/run", null).status()).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM reconciliation_discrepancies WHERE kind = 'REFUND_FAILED' AND refund_id = ? AND status = 'OPEN'", refund)).as("a human sees it").isEqualTo(1);

        simPay.injectFault(Fault.NONE);
        assertThat(api.post(admin, "/api/v1/admin/refunds/" + refund + "/retry", null).status()).isEqualTo(200);
        outbox.drain();
        assertThat(count("SELECT count(*) FROM audit_logs WHERE action = 'REFUND_RETRY_REQUESTED' AND entity_id = ?", refund.toString())).as("who retried a refund is on record").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_logs WHERE action = 'LEDGER_RECONCILIATION_TRIGGERED'")).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM refunds WHERE id = ?", String.class, refund)).isEqualTo("SUCCEEDED");
        assertThat(count("SELECT count(*) FROM refunds WHERE intent_id = (SELECT id FROM payment_intents WHERE commitment_id = ?)", ca)).as("same refund, not a second one").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount ELSE -e.amount END), 0) FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id "
                + "WHERE j.group_id = ? AND e.account_code = 'PROVIDER_CLEARING'", BigDecimal.class, group)).as("the %s went back", paid).isEqualByComparingTo("0");
    }

    @Test
    void anUnreachableSupplier_doesNotFailTheGroup_andThePurchaseGoesThroughOnceItIsBack() {
        TestUser admin = admin(), organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID variant = variant();
        UUID group = openGroup(organizer, variant, 20);
        Supplier s = activeSupplier(admin, variant, "SIMULATED");
        Res q = quote(s, group, "0", "1", "9.00");
        assertThat(api.post(organizer, "/api/v1/groups/" + group + "/quotes/" + q.id() + "/accept", null).status()).isEqualTo(200);
        simSupplier.script(group, Mode.UNAVAILABLE, 0);
        UUID ca = joined(a, group, 12), cb = joined(b, group, 8);
        payOk(a, ca);
        payOk(b, cb);

        assertThat(groupStatus(group)).as("the supplier being down is not a reason to give up").isNotEqualTo("FAILED");
        UUID po = jdbc.queryForObject("SELECT id FROM purchase_orders WHERE group_id = ?", UUID.class, group);
        Map<String, Object> e = event("PURCHASE_ORDER_SUBMIT", po);
        assertThat(e.get("status")).isEqualTo("RETRY");
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", group)).as("nobody is refunded while we are still trying").isZero();

        simSupplier.script(group, Mode.SUCCESS, 0);
        clock.advance(Duration.ofMinutes(20));
        outbox.drain();
        assertThat(event("PURCHASE_ORDER_SUBMIT", po).get("status")).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT status FROM purchase_orders WHERE id = ?", String.class, po)).isEqualTo("PURCHASED");
        assertThat(groupStatus(group)).isIn("PURCHASED", "DISTRIBUTING", "COMPLETED");
        assertThat(count("SELECT count(*) FROM purchase_orders WHERE group_id = ?", group)).as("one purchase order however many tries").isEqualTo(1);
    }

    @Test
    void anEventThatKeepsFailingEndsInTheDeadLetterQueue_andReplayingItFinishesTheWork() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), admin = superAdmin();
        UUID group = openGroup(organizer, variant(), 5);
        simPay.injectFault(Fault.SERVER_ERROR);
        UUID commitment = joined(a, group, 5);
        UUID intent = intentOf(a, commitment);
        int max = props.outbox().policyFor("PAYMENT_INITIATE").maxAttempts();
        for (int i = 0; i < max + 2; i++) {
            clock.advance(Duration.ofHours(1));
            outbox.drain();
        }
        Map<String, Object> e = event("PAYMENT_INITIATE", intent);
        assertThat(e.get("status")).as("after %d attempts the event is parked, not retried forever", max).isEqualTo("DEAD_LETTER");
        assertThat(((Number) e.get("attempts")).intValue()).isEqualTo(max);
        assertThat(api.get(admin, "/api/v1/admin/outbox/stats").json().at("/counts/DEAD_LETTER").asLong()).isGreaterThanOrEqualTo(1);

        simPay.injectFault(Fault.NONE);
        UUID eventId = jdbc.queryForObject("SELECT id FROM outbox_events WHERE event_type = 'PAYMENT_INITIATE' AND aggregate_id = ?", UUID.class, intent.toString());
        assertThat(api.post(admin, "/api/v1/admin/outbox/" + eventId + "/replay", null).status()).isEqualTo(200);
        outbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM payment_intents WHERE id = ?", String.class, intent)).isEqualTo("PENDING");
        assertThat(event("PAYMENT_INITIATE", intent).get("status")).isEqualTo("COMPLETED");
    }
}
