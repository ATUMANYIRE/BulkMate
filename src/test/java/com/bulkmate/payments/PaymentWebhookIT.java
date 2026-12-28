package com.bulkmate.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class PaymentWebhookIT extends FlowSupport {
    @Autowired RefundService refundService;
    @Autowired PaymentIntentRepository intentRepo;
    @Autowired TransactionTemplate tx;

    /** One locked group with a single participant: returns what a test needs to talk to the webhook. */
    record Locked(TestUser user, UUID group, UUID commitment, UUID intent, String reference, BigDecimal amount) {}

    private Locked locked() {
        TestUser organizer = api.registerVerified("organizer"), u = api.registerVerified("payer");
        UUID group = openGroup(organizer, variant(), 10);
        UUID c = joined(u, group, 10);
        UUID intent = intentOf(u, c);
        String ref = jdbc.queryForObject("SELECT provider_reference FROM payment_intents WHERE id = ?", String.class, intent);
        return new Locked(u, group, c, intent, ref, at(commitment(u, c), "/cost/total"));
    }

    private Res webhook(SimulatedPaymentProvider.Signed s) {
        return api.rawPost("/api/v1/payments/webhooks/simulated", new String(s.body(), java.nio.charset.StandardCharsets.UTF_8),
                Map.of(SimulatedPaymentProvider.SIGNATURE_HEADER, s.signature()));
    }

    private SimulatedPaymentProvider.Signed success(Locked l, String eventId, String txId, BigDecimal amount) {
        return simPay.signedEvent(eventId, "payment.succeeded", l.reference(), txId, amount, "USD", null);
    }

    private String uid() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    @Test
    void duplicateWebhook_isAcknowledgedButChangesNothing() {
        Locked l = locked();
        String tx1 = "sim_tx_" + uid();
        var ev = success(l, "evt_" + uid(), tx1, l.amount());
        Res first = webhook(ev);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        assertThat(first.str("outcome")).isEqualTo("PAID");
        assertThat(webhook(ev).str("outcome")).as("same event delivered again").isEqualTo("DUPLICATE");
        assertThat(webhook(success(l, "evt_" + uid(), tx1, l.amount())).str("outcome")).as("same transaction under a new event id").isEqualTo("DUPLICATE_TRANSACTION");
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE intent_id = ?", l.intent())).isEqualTo(1);
        assertThat(groupStatus(l.group())).isEqualTo("FUNDED");
        assertThat(commitment(l.user(), l.commitment()).str("status")).isEqualTo("PAID");

        // a genuinely second payment for an already-paid intent is refunded, never kept
        Res again = webhook(success(l, "evt_" + uid(), "sim_tx_" + uid(), l.amount()));
        assertThat(again.str("outcome")).isEqualTo("DUPLICATE_PAYMENT_REFUNDED");
        assertThat(api.get(l.user(), "/api/v1/payments/intents/" + l.intent()).str("status")).as("original payment untouched").isEqualTo("SUCCEEDED");
        assertThat(count("SELECT count(*) FROM refunds WHERE intent_id = ? AND reason = 'DUPLICATE_PAYMENT'", l.intent())).isEqualTo(1);
    }

    @Test
    void forgedOrTamperedWebhooks_areRejectedAndChangeNothing() {
        Locked l = locked();
        var ev = success(l, "evt_" + uid(), "sim_tx_" + uid(), l.amount());
        String body = new String(ev.body(), java.nio.charset.StandardCharsets.UTF_8);
        String h = SimulatedPaymentProvider.SIGNATURE_HEADER;

        Res bad = api.rawPost("/api/v1/payments/webhooks/simulated", body, Map.of(h, "0".repeat(64)));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.str("code")).isEqualTo("INVALID_WEBHOOK");
        assertThat(api.rawPost("/api/v1/payments/webhooks/simulated", body, Map.of()).status()).as("no signature").isEqualTo(400);
        String tampered = body.replace(l.amount().toPlainString(), "0.01");
        assertThat(api.rawPost("/api/v1/payments/webhooks/simulated", tampered, Map.of(h, ev.signature())).status()).as("body altered after signing").isEqualTo(400);
        assertThat(api.rawPost("/api/v1/payments/webhooks/simulated", "not json", Map.of(h, ev.signature())).status()).isEqualTo(400);
        assertThat(api.rawPost("/api/v1/payments/webhooks/nonexistent", body, Map.of(h, ev.signature())).status()).isEqualTo(404);

        assertThat(api.get(l.user(), "/api/v1/payments/intents/" + l.intent()).str("status")).isEqualTo("PENDING");
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE intent_id = ?", l.intent())).isZero();
        assertThat(webhook(ev).str("outcome")).as("the genuine event still works afterwards").isEqualTo("PAID");
    }

    @Test
    void wrongAmount_raisesFraudFlag_isRefunded_andDoesNotCountAsPayment() {
        TestUser admin = admin();
        Locked l = locked();
        Res r = webhook(success(l, "evt_" + uid(), "sim_tx_" + uid(), new BigDecimal("1.00")));
        assertThat(r.str("outcome")).isEqualTo("AMOUNT_MISMATCH_REFUNDED");
        assertThat(api.get(l.user(), "/api/v1/payments/intents/" + l.intent()).str("status")).isEqualTo("PENDING");
        assertThat(groupStatus(l.group())).isEqualTo("PAYMENT_PENDING");
        assertThat(at(api.get(l.user(), "/api/v1/payments/intents/" + l.intent() + "/refunds"), "/0/amount")).isEqualByComparingTo("1.00");

        Res flags = api.get(admin, "/api/v1/admin/fraud-flags?status=OPEN");
        assertThat(flags.status()).isEqualTo(200);
        String flagId = null;
        for (var f : flags.json().path("items")) if (l.intent().toString().equals(f.path("paymentIntentId").asText())) flagId = f.path("id").asText();
        assertThat(flagId).as("flag for this intent").isNotNull();
        assertThat(api.post(admin, "/api/v1/admin/fraud-flags/" + flagId + "/resolve", Map.of("status", "CONFIRMED")).str("status")).isEqualTo("CONFIRMED");
        assertThat(api.post(admin, "/api/v1/admin/fraud-flags/" + flagId + "/resolve", Map.of("status", "CLEARED")).status()).isEqualTo(409);

        payOk(l.user(), l.commitment());                         // the participant can still pay the right amount
        assertThat(groupStatus(l.group())).isEqualTo("FUNDED");
        // the rejected transaction must not be mistaken for the paying one when money is later returned
        Refund back = tx.execute(st -> refundService.refund(intentRepo.findById(l.intent()).orElseThrow(), new BigDecimal("5.00"), "TEST", "after-mismatch"));
        assertThat(back.getStatus()).as("refunds are asynchronous: recorded as PENDING until the provider confirms").isEqualTo("PENDING");
        outbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM refunds WHERE id = ?", String.class, back.getId())).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transactions WHERE intent_id = ? AND amount = 1.00", String.class, l.intent())).isEqualTo("REJECTED");
    }

    @Test
    void unknownReference_isRecordedAndIgnored() {
        var s = simPay.signedEvent("evt_" + uid(), "payment.succeeded", "sim_pi_doesnotexist", "sim_tx_" + uid(), new BigDecimal("5.00"), "USD", null);
        Res r = webhook(s);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.str("outcome")).isEqualTo("UNKNOWN_REFERENCE");
    }

    private void setIntentAge(UUID intent, Duration age) {
        jdbc.update("UPDATE payment_intents SET created_at = ? WHERE id = ?", java.sql.Timestamp.from(java.time.Instant.now(clock).minus(age)), intent);
    }

    @Test
    void lostWebhook_isRepairedByReconciliation() {
        TestUser admin = admin();
        Locked l = locked();
        assertThat(pay(l.user(), l.commitment(), "SUCCESS_WITHOUT_WEBHOOK").str("result")).isEqualTo("LEDGER_UPDATED_NO_WEBHOOK");
        assertThat(api.get(l.user(), "/api/v1/payments/intents/" + l.intent()).str("status")).as("our side never heard about it").isEqualTo("PENDING");
        // created_at comes from the DB/JVM clock, reconciliation ages from the app Clock (which other tests move): pin the age explicitly
        setIntentAge(l.intent(), Duration.ofMinutes(1));
        reconciliation.reconcile();
        assertThat(api.get(l.user(), "/api/v1/payments/intents/" + l.intent()).str("status")).as("too recent to reconcile").isEqualTo("PENDING");

        setIntentAge(l.intent(), Duration.ofMinutes(16));
        Res rep = api.post(admin, "/api/v1/admin/payments/reconcile", null);
        assertThat(rep.status()).isEqualTo(200);
        assertThat(api.get(l.user(), "/api/v1/payments/intents/" + l.intent()).str("status")).isEqualTo("SUCCEEDED");
        assertThat(groupStatus(l.group())).isEqualTo("FUNDED");
        assertThat(commitment(l.user(), l.commitment()).str("status")).isEqualTo("PAID");
        reconciliation.reconcile();                              // running it again is harmless
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE intent_id = ?", l.intent())).isEqualTo(1);
    }

    @Test
    void refunds_areCappedAtWhatWasPaid_andIdempotent() {
        Locked l = locked();
        payOk(l.user(), l.commitment());
        PaymentIntent intent = intentRepo.findById(l.intent()).orElseThrow();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> refundService.refund(intentRepo.findById(l.intent()).orElseThrow(), l.amount().add(BigDecimal.ONE), "TEST", "too-much")))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("code", "REFUND_EXCEEDS_PAID");
        BigDecimal part = new BigDecimal("10.00");
        UUID first = tx.execute(s -> refundService.refund(intentRepo.findById(l.intent()).orElseThrow(), part, "TEST", "part-1").getId());
        UUID again = tx.execute(s -> refundService.refund(intentRepo.findById(l.intent()).orElseThrow(), part, "TEST", "part-1").getId());
        assertThat(again).as("same key -> same refund, not a second one").isEqualTo(first);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> refundService.refund(intentRepo.findById(l.intent()).orElseThrow(), l.amount(), "TEST", "part-2")))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("code", "REFUND_EXCEEDS_PAID");
        assertThat(count("SELECT count(*) FROM refunds WHERE intent_id = ?", l.intent())).isEqualTo(1);
        assertThat(intent.getStatus()).isEqualTo(PaymentIntent.Status.SUCCEEDED);
    }

    @Test
    void adminCancelsFundedGroup_everyonePaidIsRefunded_ordersAreClosed() {
        TestUser admin = admin();
        Locked l = locked();
        payOk(l.user(), l.commitment());
        assertThat(groupStatus(l.group())).isEqualTo("FUNDED");
        assertThat(api.post(l.user(), "/api/v1/admin/groups/" + l.group() + "/cancel", Map.of("reason", "x")).status()).as("customers are not admins").isEqualTo(403);
        Res c = api.post(admin, "/api/v1/admin/groups/" + l.group() + "/cancel", Map.of("reason", "Supplier withdrew"));
        assertThat(c.status()).as(c.raw()).isEqualTo(200);
        assertThat(c.str("status")).isEqualTo("CANCELLED");
        assertThat(commitment(l.user(), l.commitment()).str("status")).isEqualTo("REFUNDED");
        assertThat(api.get(l.user(), "/api/v1/payments/intents/" + l.intent()).str("status")).isEqualTo("REFUNDED");
        assertThat(api.get(l.user(), "/api/v1/orders").json().at("/items/0/status").asText()).isEqualTo("REFUNDED");
        assertThat(api.post(admin, "/api/v1/admin/groups/" + l.group() + "/cancel", Map.of()).status()).as("terminal state cannot change").isEqualTo(409);
    }
}
