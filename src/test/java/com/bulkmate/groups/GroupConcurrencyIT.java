package com.bulkmate.groups;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.RefundService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Races on real PostgreSQL. Each test releases all its threads at the same instant and then checks invariants that must hold whichever
 * interleaving won: counters equal the sum of their rows, a group is moved on exactly once, and money is conserved.
 */
class GroupConcurrencyIT extends FlowSupport {
    @Autowired RefundService refundService;
    @Autowired PaymentIntentRepository intentRepo;
    @Autowired TransactionTemplate tx;

    private <T> List<T> parallel(int n, IntFunction<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch ready = new CountDownLatch(n), go = new CountDownLatch(1);
            List<Future<T>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                final int idx = i;
                Callable<T> c = () -> {
                    ready.countDown();
                    go.await();
                    return task.apply(idx);
                };
                fs.add(pool.submit(c));
            }
            ready.await();
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : fs) out.add(f.get());
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<TestUser> users(int n, String prefix) {
        List<TestUser> us = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            TestUser u = api.registerVerified(prefix + i);
            u.token();
            us.add(u);
        }
        return us;
    }

    private BigDecimal net(UUID group, String account) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount ELSE -e.amount END), 0) FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id "
                + "WHERE j.group_id = ? AND e.account_code = ?", BigDecimal.class, group, account);
    }

    private void assertCountersMatchRows(UUID g) {
        assertThat(group(g).json().path("committedQuantity").asLong()).as("committed quantity equals the sum of live commitments")
                .isEqualTo(count("SELECT COALESCE(SUM(quantity), 0) FROM commitments WHERE group_id = ? AND status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID')", g));
        assertThat(group(g).json().path("participantCount").asLong()).as("participant count equals the number of live commitments")
                .isEqualTo(count("SELECT count(*) FROM commitments WHERE group_id = ? AND status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID')", g));
    }

    @Test
    void quantityChangesRacingWithdrawals_keepEveryCounterExact() throws Exception {
        TestUser org = api.registerVerified("organizer");
        UUID g = openGroup(org, variant(), 1000);
        List<TestUser> us = users(12, "q");
        List<UUID> cs = new ArrayList<>();
        for (TestUser u : us) cs.add(joined(u, g, 5));

        List<Res> rs = parallel(12, i -> i < 6 ? api.patch(us.get(i), "/api/v1/commitments/" + cs.get(i), Map.of("quantity", 8)) : api.delete(us.get(i), "/api/v1/commitments/" + cs.get(i)));
        assertThat(rs).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isBetween(200, 204));
        assertThat(group(g).json().path("committedQuantity").asInt()).isEqualTo(6 * 8);
        assertThat(group(g).json().path("participantCount").asInt()).isEqualTo(6);
        assertCountersMatchRows(g);
        assertThat(groupStatus(g)).isEqualTo("OPEN");
    }

    @Test
    void joinsRacingTheOrganizersCancellation_leaveNothingLiveInACancelledGroup() throws Exception {
        TestUser org = api.registerVerified("organizer");
        UUID g = openGroup(org, variant(), 1000);
        List<TestUser> us = users(12, "j");

        List<Res> rs = parallel(13, i -> i < 12 ? join(us.get(i), g, 1) : api.post(org, "/api/v1/groups/" + g + "/cancel", Map.of("reason", "changed my mind")));
        assertThat(rs).allSatisfy(r -> assertThat(r.status()).as("no request may end in a server error: " + r.raw()).isLessThan(500));
        assertThat(rs.get(12).status()).as(rs.get(12).raw()).isEqualTo(200);
        assertThat(groupStatus(g)).isEqualTo("CANCELLED");
        assertThat(count("SELECT count(*) FROM commitments WHERE group_id = ? AND status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID')", g)).as("nobody is left committed to a cancelled group").isZero();
        // a terminated group keeps its final counters as a record of what it had reached, so they are not compared with the (now cancelled) rows
        long cancelled = count("SELECT count(*) FROM commitments WHERE group_id = ? AND status = 'CANCELLED'", g);
        assertThat(rs.subList(0, 12).stream().filter(r -> r.status() == 201).count()).as("every join that was accepted ended up cancelled with the group").isEqualTo(cancelled);
    }

    @Test
    void severalSchedulersAtTheDeadline_moveTheGroupOnExactlyOnce() throws Exception {
        TestUser org = api.registerVerified("organizer");
        Map<String, Object> body = groupBody(variant(), 15);
        body.put("lockPolicy", "AT_DEADLINE");              // the target is met by the five joins below, but the group waits for its deadline
        UUID g = openGroup(org, body);
        List<TestUser> us = users(5, "d");
        for (TestUser u : us) joined(u, g, 3);
        assertThat(groupStatus(g)).isEqualTo("TARGET_REACHED");

        clock.advance(Duration.ofDays(11));
        parallel(4, i -> lifecycle.processDeadlines());
        assertThat(groupStatus(g)).isEqualTo("PAYMENT_PENDING");
        assertThat(count("SELECT count(*) FROM payment_intents WHERE group_id = ?", g)).as("one payment request per participant, however many sweeps ran").isEqualTo(5);
        assertThat(count("SELECT count(DISTINCT commitment_id) FROM payment_intents WHERE group_id = ?", g)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM audit_logs WHERE entity_id = ? AND action LIKE 'GROUP_%LOCK%'", g.toString())).isLessThanOrEqualTo(1);
    }

    @Test
    void theLastPaymentRacingThePaymentDeadline_neverStrandsMoney() throws Exception {
        for (int round = 0; round < 4; round++) {
            TestUser org = api.registerVerified("organizer");
            TestUser a = api.registerVerified("alice"), b = api.registerVerified("bob");
            UUID g = openGroup(org, variant(), 40);
            UUID ca = joined(a, g, 25), cb = joined(b, g, 15);
            BigDecimal paidA = at(commitment(a, ca), "/cost/total"), paidB = at(commitment(b, cb), "/cost/total");
            payOk(a, ca);
            UUID intentB = intentOf(b, cb);
            clock.advance(Duration.ofHours(24).plusMinutes(1));

            parallel(2, i -> i == 0 ? api.post(b, "/api/v1/payments/intents/" + intentB + "/simulate", Map.of("outcome", "SUCCESS")) : (Object) lifecycle.processPaymentDeadlines());
            for (int i = 0; i < 3; i++) outbox.drain();                       // refunds are asynchronous

            String status = groupStatus(g);
            assertThat(status).as("round %d", round).isIn("FUNDED", "FAILED");
            if (status.equals("FUNDED")) {
                assertThat(commitment(a, ca).str("status")).isEqualTo("PAID");
                assertThat(commitment(b, cb).str("status")).isEqualTo("PAID");
                assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", g)).as("nothing is refunded in a funded group").isZero();
                assertThat(net(g, "PROVIDER_CLEARING")).isEqualByComparingTo(paidA.add(paidB));
            } else {
                assertThat(net(g, "PROVIDER_CLEARING")).as("a failed group holds none of the collected money").isEqualByComparingTo("0");
                assertThat(count("SELECT count(*) FROM commitments WHERE group_id = ? AND status = 'PAID'", g)).isZero();
            }
            assertThat(count("SELECT count(*) FROM (SELECT journal_id FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id WHERE j.group_id = ? GROUP BY journal_id "
                    + "HAVING SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) <> 0) x", g)).isZero();
        }
    }

    @Test
    void theSameCallbackDeliveredManyTimesAtOnce_isCapturedOnce() throws Exception {
        TestUser org = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID g = openGroup(org, variant(), 10);
        UUID ca = joined(a, g, 10);
        UUID intent = intentOf(a, ca);
        BigDecimal total = at(commitment(a, ca), "/cost/total");
        String ref = jdbc.queryForObject("SELECT provider_reference FROM payment_intents WHERE id = ?", String.class, intent);
        var ev = simPay.signedEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), "payment.succeeded", ref, "sim_tx_" + UUID.randomUUID().toString().substring(0, 10), total, "USD", null);

        List<Res> rs = parallel(8, i -> api.rawPost("/api/v1/payments/webhooks/SIMULATED", new String(ev.body(), StandardCharsets.UTF_8), Map.of("x-bulkmate-signature", ev.signature())));
        assertThat(rs).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isEqualTo(200));
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE intent_id = ?", intent)).as("one capture however many deliveries").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE group_id = ? AND kind = 'PAYMENT_RECEIPT'", g)).isEqualTo(1);
        assertThat(net(g, "PROVIDER_CLEARING")).isEqualByComparingTo(total);
        assertThat(groupStatus(g)).isEqualTo("FUNDED");
    }

    @Test
    void refundsRacingOnOneCapture_neverExceedWhatWasCollected() throws Exception {
        TestUser org = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID g = openGroup(org, variant(), 10);
        UUID ca = joined(a, g, 10);
        payOk(a, ca);
        UUID intent = intentOf(a, ca);
        UUID txId = jdbc.queryForObject("SELECT id FROM payment_transactions WHERE intent_id = ?", UUID.class, intent);
        BigDecimal captured = jdbc.queryForObject("SELECT amount FROM payment_transactions WHERE id = ?", BigDecimal.class, txId);
        BigDecimal part = captured.divide(BigDecimal.valueOf(2), 2, java.math.RoundingMode.DOWN);       // two of these fit; a third and fourth must not

        List<Boolean> accepted = parallel(4, i -> {
            try {
                tx.executeWithoutResult(s -> refundService.refund(intentRepo.findById(intent).orElseThrow(), part, "RACE", "race-" + i));
                return true;
            } catch (RuntimeException e) {
                return false;                                    // refused: the cap held (ApiException, or the database trigger as the last line of defence)
            }
        });
        for (int i = 0; i < 3; i++) outbox.drain();
        BigDecimal refunded = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM refunds WHERE transaction_id = ? AND status <> 'FAILED'", BigDecimal.class, txId);
        assertThat(refunded).as("refunds never exceed the captured amount").isLessThanOrEqualTo(captured);
        assertThat(accepted.stream().filter(b -> b).count()).as("only as many refunds as fit were accepted").isLessThanOrEqualTo(2);
        assertThat(net(g, "PROVIDER_CLEARING")).isEqualByComparingTo(captured.subtract(refunded));
    }
}
