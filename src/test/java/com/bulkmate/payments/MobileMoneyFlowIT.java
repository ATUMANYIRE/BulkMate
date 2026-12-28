package com.bulkmate.payments;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * The mobile-money style flow (the participant supplies the wallet number, every attempt is single-use and a retry is the participant's own
 * decision), exercised with a TEST-ONLY provider that behaves like that. It moves no money and is not a model of MTN or Airtel.
 */
@Import(MobileMoneyFlowIT.Config.class)
@TestPropertySource(properties = "bulkmate.payments.default-provider=TEST_MOMO")
class MobileMoneyFlowIT extends FlowSupport {

    static class MomoLikeProvider extends SimulatedPaymentProvider {
        MomoLikeProvider(JdbcTemplate jdbc, BulkMateProperties props, ObjectMapper mapper) {
            super(jdbc, props, mapper);
        }

        @Override public String code() { return "TEST_MOMO"; }
        @Override public boolean requiresPayerDetails() { return true; }
        @Override public boolean retryOnSameSession() { return false; }
        @Override public Set<String> supportedNetworks() { return Set.of("MTN_MOMO", "AIRTEL_MONEY"); }
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        MomoLikeProvider momoLikeProvider(JdbcTemplate jdbc, BulkMateProperties props, ObjectMapper mapper) {
            return new MomoLikeProvider(jdbc, props, mapper);
        }
    }

    private Res webhook(SimulatedPaymentProvider.Signed s) {
        return api.rawPost("/api/v1/payments/webhooks/test_momo", new String(s.body(), StandardCharsets.UTF_8), Map.of(SimulatedPaymentProvider.SIGNATURE_HEADER, s.signature()));
    }

    private String providerRef(UUID intent) {
        return jdbc.queryForObject("SELECT provider_reference FROM payment_intents WHERE id = ?", String.class, intent);
    }

    private String status(UUID intent) {
        return jdbc.queryForObject("SELECT status FROM payment_intents WHERE id = ?", String.class, intent);
    }

    private Res pay(TestUser u, UUID intent, String msisdn, String network) {
        Map<String, Object> body = network == null ? Map.of("msisdn", msisdn) : Map.of("msisdn", msisdn, "network", network);
        return api.post(u, "/api/v1/payments/intents/" + intent + "/pay", body);
    }

    private SimulatedPaymentProvider.Signed event(String type, UUID intent, BigDecimal amount, String failureCode) {
        return simPay.signedEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), type, providerRef(intent), "momo_tx_" + UUID.randomUUID().toString().substring(0, 10), amount, "USD", failureCode);
    }

    @Test
    void nothingIsRequestedFromTheProviderUntilTheParticipantChoosesToPay_andOnlyAValidWalletIsAccepted() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 5);
        UUID commitment = joined(a, group, 5);
        UUID intent = intentOf(a, commitment);

        assertThat(status(intent)).isEqualTo("CREATED");
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'PAYMENT_INITIATE' AND aggregate_id = ?", intent.toString())).as("no charge request without the participant").isZero();
        long ledgerBefore = count("SELECT count(*) FROM simulated_ledger WHERE kind = 'PAYMENT'");

        assertThat(pay(a, intent, "12345", "MTN_MOMO").str("code")).isEqualTo("INVALID_PHONE_NUMBER");
        assertThat(pay(a, intent, "+254712345678", "MTN_MOMO").str("code")).as("another country").isEqualTo("INVALID_PHONE_NUMBER");
        assertThat(pay(a, intent, "0788123456", "ORANGE").str("code")).as("an operator we do not support").isEqualTo("UNSUPPORTED_NETWORK");
        assertThat(pay(a, intent, "0788123456", null).str("code")).as("a prefix alone does not prove the network: the participant must say").isEqualTo("UNSUPPORTED_NETWORK");
        assertThat(status(intent)).as("rejected requests change nothing").isEqualTo("CREATED");

        TestUser other = api.registerVerified("mallory");
        assertThat(pay(other, intent, "0788123456", "MTN_MOMO").status()).as("someone else's payment").isEqualTo(404);

        Res ok = pay(a, intent, "0788 123 456", "MTN_MOMO");
        assertThat(ok.status()).as(ok.raw()).isEqualTo(202);
        assertThat(status(intent)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT payer_msisdn FROM payment_intents WHERE id = ?", String.class, intent)).isEqualTo("+250788123456");
        assertThat(jdbc.queryForObject("SELECT merchant_reference FROM payment_attempts WHERE intent_id = ? AND attempt = 1", String.class, intent)).isEqualTo("pi:" + commitment);
        assertThat(pay(a, intent, "0788123456", "MTN_MOMO").str("code")).as("an attempt already in flight is never charged twice").isEqualTo("PAYMENT_NOT_STARTABLE");
        assertThat(count("SELECT count(*) FROM simulated_ledger WHERE kind = 'PAYMENT'")).as("exactly one collection request reached the provider").isEqualTo(ledgerBefore + 1);
    }

    @Test
    void aFailedAttemptIsNeverRetriedByTheSystem_theParticipantStartsTheNextOne_andALateSuccessForTheOldOneIsRefunded() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 5);
        UUID commitment = joined(a, group, 5);
        UUID intent = intentOf(a, commitment);
        BigDecimal total = at(commitment(a, commitment), "/cost/total");
        assertThat(pay(a, intent, "0788123456", "MTN_MOMO").status()).isEqualTo(202);
        String firstRef = providerRef(intent);

        assertThat(webhook(event("payment.failed", intent, null, "INSUFFICIENT_FUNDS")).status()).isEqualTo(200);
        assertThat(status(intent)).isEqualTo("FAILED");
        outbox.drain();
        assertThat(count("SELECT count(*) FROM payment_attempts WHERE intent_id = ?", intent)).as("no second charge request on its own").isEqualTo(1);
        assertThat(groupStatus(group)).as("the group keeps waiting inside its payment window").isEqualTo("PAYMENT_PENDING");

        assertThat(pay(a, intent, "0788123456", "MTN_MOMO").status()).isEqualTo(202);
        assertThat(jdbc.queryForObject("SELECT attempt FROM payment_intents WHERE id = ?", Integer.class, intent)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT merchant_reference FROM payment_attempts WHERE intent_id = ? AND attempt = 2", String.class, intent)).isEqualTo("pi:" + commitment + ":a2");
        assertThat(webhook(event("payment.succeeded", intent, total, null)).status()).isEqualTo(200);
        assertThat(status(intent)).isEqualTo("SUCCEEDED");
        assertThat(groupStatus(group)).isEqualTo("FUNDED");

        // the provider now reports attempt 1 as paid after all (late, out of order): the money arrived, we hold it for no purpose, so it goes back
        var late = simPay.signedEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), "payment.succeeded", firstRef, "momo_tx_late_" + UUID.randomUUID().toString().substring(0, 8), total, "USD", null);
        assertThat(webhook(late).status()).isEqualTo(200);
        for (int i = 0; i < 3; i++) outbox.drain();
        assertThat(status(intent)).as("the intent stays paid exactly once").isEqualTo("SUCCEEDED");
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE intent_id = ? AND status = 'SUCCEEDED'", intent)).as("the paying capture").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE intent_id = ? AND status = 'REJECTED'", intent)).as("the late capture is recorded, not counted as payment").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM refunds WHERE intent_id = ? AND status = 'SUCCEEDED'", intent)).as("and it was returned").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount ELSE -e.amount END), 0) FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id "
                + "WHERE j.group_id = ? AND e.account_code = 'PROVIDER_CLEARING'", BigDecimal.class, group)).as("only one payment is kept").isEqualByComparingTo(total);
    }

    @Test
    void theNumberOfAttemptsIsCapped() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), admin = superAdmin();
        setSetting(admin, "payments.max_attempts", "2");
        try {
            UUID group = openGroup(organizer, variant(), 5);
            UUID intent = intentOf(a, joined(a, group, 5));
            for (int attempt = 1; attempt <= 2; attempt++) {
                assertThat(pay(a, intent, "0788123456", "MTN_MOMO").status()).as("attempt %d", attempt).isEqualTo(202);
                assertThat(webhook(event("payment.failed", intent, null, "TIMEOUT")).status()).isEqualTo(200);
            }
            Res third = pay(a, intent, "0788123456", "MTN_MOMO");
            assertThat(third.status()).isEqualTo(409);
            assertThat(third.str("code")).isEqualTo("TOO_MANY_PAYMENT_ATTEMPTS");
            assertThat(count("SELECT count(*) FROM payment_attempts WHERE intent_id = ?", intent)).isEqualTo(2);
        } finally {
            setSetting(admin, "payments.max_attempts", "5");
        }
    }
}
