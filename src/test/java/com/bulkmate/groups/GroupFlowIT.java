package com.bulkmate.groups;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import com.bulkmate.suppliers.SimulatedSupplierProvider.Mode;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The whole commit-then-pay lifecycle on real PostgreSQL + Redis, driven only through the public HTTP API (plus the simulated provider). */
class GroupFlowIT extends FlowSupport {

    private UUID orderOf(TestUser u) {
        return UUID.fromString(api.get(u, "/api/v1/orders").json().at("/items/0/id").asText());
    }

    private Res order(TestUser u) {
        return api.get(u, "/api/v1/orders/" + orderOf(u));
    }

    private UUID purchaseOrderOf(TestUser admin, UUID group) {
        return UUID.fromString(api.get(admin, "/api/v1/admin/groups/" + group + "/purchase-orders").json().at("/0/id").asText());
    }

    @Test
    void twentyStepWorkflow_fromDraftToCompletedGroup() {
        TestUser admin = admin();
        TestUser organizer = api.registerVerified("organizer");
        TestUser a = api.registerVerified("alice"), b = api.registerVerified("bob"), c = api.registerVerified("carol");
        UUID variant = variant();

        // organizer drafts, then publishes; a draft is invisible to everyone else
        Map<String, Object> body = groupBody(variant, 100);
        body.put("publish", false);
        UUID group = openGroup(organizer, body);
        assertThat(api.get(organizer, "/api/v1/groups/" + group).str("status")).isEqualTo("DRAFT");
        assertThat(api.get(a, "/api/v1/groups/" + group).status()).isEqualTo(404);
        assertThat(group(group).status()).as("anonymous callers cannot see drafts").isEqualTo(404);
        assertThat(api.post(organizer, "/api/v1/groups/" + group + "/publish", null).str("status")).isEqualTo("OPEN");
        Res open = group(group);
        assertThat(open.str("priceSource")).isEqualTo("ESTIMATED");
        assertThat(open.str("retailPriceBasis")).isEqualTo("ADVERTISED_UNVERIFIED");
        assertThat(dec(open, "currentUnitPrice")).isEqualByComparingTo("10.00");

        // supplier quotes a SUPPLIER-QUOTED price; only the organizer can accept it
        Supplier supplier = activeSupplier(admin, variant, "MANUAL");
        Res q = quote(supplier, group, "30.00", "1", "9.00", "50", "7.00", "100", "5.50");
        assertThat(q.status()).as(q.raw()).isEqualTo(201);
        assertThat(api.post(a, "/api/v1/groups/" + group + "/quotes/" + q.id() + "/accept", null).status()).isEqualTo(403);
        Res accepted = api.post(organizer, "/api/v1/groups/" + group + "/quotes/" + q.id() + "/accept", null);
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(200);
        assertThat(accepted.str("priceSource")).isEqualTo("SUPPLIER_QUOTED");

        // participants commit; nobody is asked to pay before the target is reached
        UUID ca = joined(a, group, 40), cb = joined(b, group, 30);
        assertThat(groupStatus(group)).isEqualTo("OPEN");
        assertThat(count("SELECT count(*) FROM payment_intents WHERE group_id = ?", group)).isZero();
        Res estimate = commitment(a, ca);
        assertThat(estimate.json().at("/cost/binding").asBoolean()).isFalse();
        assertThat(estimate.str("status")).isEqualTo("ACTIVE");
        UUID cc = joined(c, group, 35);   // 105 >= 100: target reached, the group locks and payments are requested

        // lock: final prices frozen from the quoted tier, shared cost split exactly, platform fee added
        Res locked = group(group);
        assertThat(locked.str("status")).isEqualTo("PAYMENT_PENDING");
        assertThat(dec(locked, "finalUnitPrice")).isEqualByComparingTo("5.50");
        assertThat(dec(locked, "finalTotal")).isEqualByComparingTo("624.83");
        assertThat(dec(locked, "quotedSavings")).isEqualByComparingTo("1522.50");
        Res ra = commitment(a, ca), rb = commitment(b, cb), rc = commitment(c, cc);
        assertThat(ra.str("status")).isEqualTo("PAYMENT_PENDING");
        assertThat(at(ra, "/cost/total")).isEqualByComparingTo("238.03");
        assertThat(at(rb, "/cost/total")).isEqualByComparingTo("178.52");
        assertThat(at(rc, "/cost/total")).isEqualByComparingTo("208.28");
        assertThat(at(ra, "/cost/sharedCostShare").add(at(rb, "/cost/sharedCostShare")).add(at(rc, "/cost/sharedCostShare"))).isEqualByComparingTo("30.00");
        assertThat(api.delete(a, "/api/v1/commitments/" + ca).status()).as("cannot withdraw after lock").isEqualTo(409);
        assertThat(join(admin, group, 1).status()).as("group no longer accepting").isEqualTo(409);

        // payments are simulated and say so; paying is explicit, per participant
        Res intent = api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca));
        assertThat(intent.json().path("simulated").asBoolean()).isTrue();
        assertThat(intent.str("provider")).isEqualTo("SIMULATED");
        assertThat(at(intent, "/amount")).isEqualByComparingTo("238.03");
        payOk(a, ca);
        payOk(b, cb);
        assertThat(groupStatus(group)).isEqualTo("PAYMENT_PENDING");
        payOk(c, cc);

        // funded -> purchase order sent to the (manual) supplier
        assertThat(groupStatus(group)).isEqualTo("PURCHASING");
        UUID po = purchaseOrderOf(admin, group);
        Res poRes = api.get(supplier.user(), "/api/v1/purchase-orders/" + po);
        assertThat(poRes.str("status")).isEqualTo("SUBMITTED");
        assertThat(poRes.json().path("orderedQuantity").asInt()).isEqualTo(105);
        assertThat(api.post(a, "/api/v1/purchase-orders/" + po + "/confirm", Map.of("purchasedQuantity", 105)).status()).as("buyer cannot confirm").isEqualTo(404);
        Res confirmed = api.post(supplier.user(), "/api/v1/purchase-orders/" + po + "/confirm", Map.of("purchasedQuantity", 105, "supplierReference", "INV-1", "actualUnitCost", "5.40"));
        assertThat(confirmed.status()).as(confirmed.raw()).isEqualTo(200);
        assertThat(confirmed.str("status")).isEqualTo("PURCHASED");

        // distribution: everyone is fully allocated; verified savings come from the real purchase cost
        Res done = group(group);
        assertThat(done.str("status")).isEqualTo("DISTRIBUTING");
        assertThat(dec(done, "verifiedSavings")).isEqualByComparingTo("1533.00");
        Res oa = order(a);
        assertThat(oa.str("status")).isEqualTo("ALLOCATED");
        assertThat(oa.json().path("allocatedQuantity").asInt()).isEqualTo(40);
        assertThat(api.post(a, "/api/v1/orders/" + oa.id() + "/ship", null).status()).as("buyer cannot ship").isEqualTo(403);
        assertThat(api.post(organizer, "/api/v1/orders/" + oa.id() + "/ship", Map.of()).status()).as("pickup order cannot be shipped").isEqualTo(409);
        for (TestUser u : List.of(a, b, c)) {
            Res r = api.post(organizer, "/api/v1/orders/" + orderOf(u) + "/ready-for-pickup", null);
            assertThat(r.str("status")).as(r.raw()).isEqualTo("READY_FOR_PICKUP");
        }
        for (TestUser u : List.of(a, b)) assertThat(api.post(u, "/api/v1/orders/" + orderOf(u) + "/confirm-receipt", null).str("status")).isEqualTo("DELIVERED");
        assertThat(groupStatus(group)).as("one order still open").isEqualTo("DISTRIBUTING");
        assertThat(api.post(c, "/api/v1/orders/" + orderOf(c) + "/confirm-receipt", null).str("status")).isEqualTo("DELIVERED");
        assertThat(groupStatus(group)).isEqualTo("COMPLETED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("FULFILLED");
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", group)).isZero();
        assertThat(api.get(supplier.user(), "/api/v1/suppliers/me").json().path("completedOrders").asInt()).isEqualTo(1);
    }

    @Test
    void targetNeverReached_groupFailsAtDeadline_withoutAnyPaymentRequest() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 100);
        UUID ca = joined(a, group, 10);
        lifecycle.processDeadlines();
        assertThat(groupStatus(group)).as("not due yet").isEqualTo("OPEN");
        clock.advance(Duration.ofDays(11));
        lifecycle.processDeadlines();
        Res g = group(group);
        assertThat(g.str("status")).isEqualTo("FAILED");
        assertThat(g.str("failureReason")).isEqualTo("TARGET_NOT_REACHED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("CANCELLED");
        assertThat(count("SELECT count(*) FROM payment_intents WHERE group_id = ?", group)).as("nobody was ever asked to pay").isZero();
        assertThat(join(a, group, 5).status()).isEqualTo(409);
        lifecycle.processDeadlines();
        assertThat(groupStatus(group)).as("sweeping again changes nothing").isEqualTo("FAILED");
    }

    @Test
    void atDeadlinePolicy_waitsForDeadline_thenLocks_andWithdrawalReopens() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        Map<String, Object> body = groupBody(variant(), 100);
        body.put("lockPolicy", "AT_DEADLINE");
        UUID group = openGroup(organizer, body);
        UUID ca = joined(a, group, 60), cb = joined(b, group, 45);
        assertThat(groupStatus(group)).as("target met but waiting for the deadline").isEqualTo("TARGET_REACHED");

        // cancel before lock: quantities, counts and status all follow
        Res cancelled = api.delete(b, "/api/v1/commitments/" + cb);
        assertThat(cancelled.str("status")).isEqualTo("CANCELLED");
        assertThat(api.delete(b, "/api/v1/commitments/" + cb).str("status")).as("idempotent withdrawal").isEqualTo("CANCELLED");
        Res g = group(group);
        assertThat(g.str("status")).isEqualTo("OPEN");
        assertThat(g.json().path("committedQuantity").asInt()).isEqualTo(60);
        assertThat(g.json().path("participantCount").asInt()).isEqualTo(1);

        // rejoin with a changed quantity, then lock at the deadline
        UUID cb2 = joined(b, group, 40);
        assertThat(api.patch(b, "/api/v1/commitments/" + cb2, Map.of("quantity", 45)).json().path("quantity").asInt()).isEqualTo(45);
        assertThat(groupStatus(group)).isEqualTo("TARGET_REACHED");
        assertThat(api.post(a, "/api/v1/groups/" + group + "/lock", null).status()).as("participants cannot lock").isEqualTo(403);
        clock.advance(Duration.ofDays(11));
        assertThat(join(api.registerVerified("late"), group, 1).status()).as("deadline passed").isEqualTo(409);
        lifecycle.processDeadlines();
        assertThat(groupStatus(group)).isEqualTo("PAYMENT_PENDING");
        assertThat(count("SELECT count(*) FROM payment_intents WHERE group_id = ?", group)).isEqualTo(2);
        assertThat(commitment(a, ca).str("status")).isEqualTo("PAYMENT_PENDING");
    }

    @Test
    void paymentFailure_isRetryable_andNothingIsPaidTwice() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 20);
        UUID ca = joined(a, group, 20);
        assertThat(groupStatus(group)).isEqualTo("PAYMENT_PENDING");
        Res failed = pay(a, ca, "FAILURE");
        assertThat(failed.str("result")).isEqualTo("PAYMENT_FAILED_RETRYABLE");
        Res intent = api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca));
        assertThat(intent.str("status")).isEqualTo("PENDING");
        assertThat(intent.json().path("failureCount").asInt()).isEqualTo(1);
        assertThat(intent.str("lastFailureCode")).isEqualTo("card_declined");
        assertThat(commitment(a, ca).str("status")).isEqualTo("PAYMENT_PENDING");
        payOk(a, ca);
        assertThat(commitment(a, ca).str("status")).isEqualTo("PAID");
        assertThat(groupStatus(group)).as("single participant, no accepted quote: funded and waiting for a purchase order").isEqualTo("FUNDED");
        List<String> statuses = api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca) + "/transactions").json().findValuesAsText("status");
        assertThat(statuses).containsExactly("FAILED", "SUCCEEDED");
        // someone else's payment is none of your business
        assertThat(api.get(organizer, "/api/v1/payments/intents/" + intentOf(a, ca)).status()).isEqualTo(404);
    }

    @Test
    void onlySomePay_groupFailsAtPaymentDeadline_paidAreRefunded_latePaymentIsRefunded() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25), cb = joined(b, group, 15);
        BigDecimal paid = at(commitment(a, ca), "/cost/total");
        payOk(a, ca);
        lifecycle.processPaymentDeadlines();
        assertThat(groupStatus(group)).as("window still open").isEqualTo("PAYMENT_PENDING");
        clock.advance(Duration.ofHours(25));
        lifecycle.processPaymentDeadlines();

        Res g = group(group);
        assertThat(g.str("status")).isEqualTo("FAILED");
        assertThat(g.str("failureReason")).isEqualTo("PAYMENT_DEADLINE_MISSED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("REFUNDED");
        assertThat(commitment(b, cb).str("status")).isEqualTo("CANCELLED");
        Res ia = api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca));
        assertThat(ia.str("status")).isEqualTo("REFUNDED");
        Res refunds = api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca) + "/refunds");
        assertThat(refunds.json().size()).isEqualTo(1);
        assertThat(at(refunds, "/0/amount")).isEqualByComparingTo(paid);
        assertThat(refunds.json().at("/0/simulated").asBoolean()).isTrue();
        assertThat(api.get(b, "/api/v1/payments/intents/" + intentOf(b, cb)).str("status")).isEqualTo("EXPIRED");

        // bob's money arrives after the window closed: it is refunded automatically, never kept
        Res late = pay(b, cb, "SUCCESS");
        assertThat(late.str("result")).isEqualTo("LATE_PAYMENT_REFUNDED");
        assertThat(api.get(b, "/api/v1/payments/intents/" + intentOf(b, cb) + "/refunds").json().at("/0/reason").asText()).isEqualTo("LATE_PAYMENT");
        assertThat(commitment(b, cb).str("status")).isEqualTo("CANCELLED");

        // re-running the job changes nothing and never double-refunds
        lifecycle.processPaymentDeadlines();
        assertThat(count("SELECT count(*) FROM refunds r JOIN payment_intents i ON i.id = r.intent_id WHERE i.group_id = ?", group)).isEqualTo(2);
    }

    @Test
    void supplierPurchaseFails_everyoneIsRefunded_andSupplierReliabilityDrops() {
        TestUser admin = admin(), organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID variant = variant();
        UUID group = openGroup(organizer, variant, 20);
        Supplier s = activeSupplier(admin, variant, "SIMULATED");
        Res q = quote(s, group, "0", "1", "9.00");
        assertThat(api.post(organizer, "/api/v1/groups/" + group + "/quotes/" + q.id() + "/accept", null).status()).isEqualTo(200);
        simSupplier.script(group, Mode.FAIL, 0);
        UUID ca = joined(a, group, 12), cb = joined(b, group, 8);
        payOk(a, ca);
        payOk(b, cb);

        Res g = group(group);
        assertThat(g.str("status")).isEqualTo("FAILED");
        assertThat(g.str("failureReason")).startsWith("SUPPLIER_PURCHASE_FAILED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("REFUNDED");
        assertThat(commitment(b, cb).str("status")).isEqualTo("REFUNDED");
        assertThat(api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca)).str("status")).isEqualTo("REFUNDED");
        assertThat(order(a).str("status")).isEqualTo("REFUNDED");
        assertThat(count("SELECT count(*) FROM purchase_orders WHERE group_id = ? AND status = 'FAILED'", group)).isEqualTo(1);
        Res me = api.get(s.user(), "/api/v1/suppliers/me");
        assertThat(me.json().path("failedOrders").asInt()).isEqualTo(1);
        assertThat(me.json().path("reliability").asDouble()).isZero();
    }

    @Test
    void shortSupply_allocatesProportionally_refundsTheDifference_andStillCompletes() {
        TestUser admin = admin(), organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID variant = variant();
        UUID group = openGroup(organizer, variant, 100);
        Supplier s = activeSupplier(admin, variant, "SIMULATED");
        assertThat(api.post(organizer, "/api/v1/groups/" + group + "/quotes/" + quote(s, group, "0", "1", "10.00").id() + "/accept", null).status()).isEqualTo(200);
        simSupplier.script(group, Mode.SHORT_SUPPLY, 80);
        UUID ca = joined(a, group, 60), cb = joined(b, group, 40);
        BigDecimal paidA = at(commitment(a, ca), "/cost/total");
        payOk(a, ca);
        payOk(b, cb);

        assertThat(groupStatus(group)).isEqualTo("DISTRIBUTING");
        Res oa = order(a), ob = order(b);
        assertThat(oa.json().path("allocatedQuantity").asInt()).isEqualTo(48);
        assertThat(ob.json().path("allocatedQuantity").asInt()).isEqualTo(32);
        assertThat(oa.str("status")).isEqualTo("ALLOCATED");
        Res refunds = api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca) + "/refunds");
        assertThat(refunds.json().at("/0/reason").asText()).isEqualTo("SHORT_SUPPLY");
        assertThat(at(refunds, "/0/amount")).isEqualByComparingTo(paidA.multiply(new BigDecimal("12")).divide(new BigDecimal("60")));   // 12 of 60 units missing
        assertThat(api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca)).str("status")).as("a partial refund keeps the payment but is now visible as its own state").isEqualTo("PARTIALLY_REFUNDED");
        assertThat(oa.json().at("/exceptions/0/type").asText()).isEqualTo("SHORT_SUPPLY");
        assertThat(count("SELECT COALESCE(SUM(a.quantity), 0) FROM order_allocations a JOIN orders o ON o.id = a.order_id WHERE o.group_id = ?", group)).isEqualTo(80);

        for (TestUser u : List.of(a, b)) assertThat(api.post(organizer, "/api/v1/orders/" + orderOf(u) + "/ready-for-pickup", null).status()).isEqualTo(200);
        for (TestUser u : List.of(a, b)) assertThat(api.post(u, "/api/v1/orders/" + orderOf(u) + "/confirm-receipt", null).status()).isEqualTo(200);
        assertThat(groupStatus(group)).isEqualTo("COMPLETED");
    }

    @Test
    void allocationsCanNeverExceedPurchasedQuantity_evenBypassingTheService() {
        TestUser admin = admin(), organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID variant = variant();
        UUID group = openGroup(organizer, variant, 10);
        Supplier s = activeSupplier(admin, variant, "SIMULATED");
        assertThat(api.post(organizer, "/api/v1/groups/" + group + "/quotes/" + quote(s, group, "0", "1", "10.00").id() + "/accept", null).status()).isEqualTo(200);
        payOk(a, joined(a, group, 10));
        UUID order = orderOf(a);
        UUID po = UUID.fromString(jdbc.queryForObject("SELECT id::text FROM purchase_orders WHERE group_id = ?", String.class, group));
        // the order is fully allocated already (10 of 10); one more unit must be refused by the database itself
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO order_allocations (id, order_id, purchase_order_id, quantity) VALUES (?, ?, ?, 1)", UUID.randomUUID(), order, po));
        assertThat(count("SELECT COALESCE(SUM(quantity), 0) FROM order_allocations WHERE purchase_order_id = ?", po)).isEqualTo(10);
    }
}
