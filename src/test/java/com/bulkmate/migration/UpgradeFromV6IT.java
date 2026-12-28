package com.bulkmate.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The upgrade path for an existing installation: a database at the pre-BHM-1 schema (V6) that already holds payments and refunds is migrated
 * forward to the current schema, and the data must come out right. Uses its own throw-away PostgreSQL container.
 */
class UpgradeFromV6IT {
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");
    static JdbcTemplate jdbc;
    static Flyway flyway;

    static UUID inFlight, paidRwf, paidUsd, overPrecise, refundPartial;

    @BeforeAll
    static void upgrade() {
        pg.start();
        DataSource ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway old = Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("6").load();
        assertThat(old.migrate().migrationsExecuted).isEqualTo(6);
        seedLegacyData();
        flyway = Flyway.configure().dataSource(ds).locations("classpath:db/migration").load();
        flyway.migrate();
    }

    @AfterAll
    static void stop() {
        pg.stop();
    }

    private static UUID user(String n) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, display_name) VALUES (?, ?, 'x', ?)", id, n + "@legacy.local", n);
        return id;
    }

    private static UUID intent(UUID group, UUID user, String status, String currency, String amount, String providerRef) {
        UUID commitment = UUID.randomUUID(), intent = UUID.randomUUID();
        jdbc.update("INSERT INTO commitments (id, group_id, user_id, quantity, currency, status) VALUES (?, ?, ?, 5, ?, 'PAID')", commitment, group, user, currency);
        jdbc.update("INSERT INTO payment_intents (id, commitment_id, group_id, user_id, provider_code, provider_reference, amount, currency, status, idempotency_key, expires_at, simulated) "
                + "VALUES (?, ?, ?, ?, 'SIMULATED', ?, ?::numeric, ?, ?, ?, now() + interval '1 day', true)", intent, commitment, group, user, providerRef, amount, currency, status, "pi:" + commitment);
        return intent;
    }

    private static UUID capture(UUID intent, String currency, String amount) {
        UUID tx = UUID.randomUUID();
        jdbc.update("INSERT INTO payment_transactions (id, intent_id, provider_code, provider_transaction_id, amount, currency, status, simulated) VALUES (?, ?, 'SIMULATED', ?, ?::numeric, ?, 'SUCCEEDED', true)",
                tx, intent, "tx_" + tx, amount, currency);
        return tx;
    }

    private static void seedLegacyData() {
        UUID product = UUID.randomUUID(), variant = UUID.randomUUID(), listing = UUID.randomUUID(), group = UUID.randomUUID(), organizer = user("organizer");
        jdbc.update("INSERT INTO products (id, name, family_key, brand, brand_key) VALUES (?, 'Rice', 'rice', 'Acme', 'acme')", product);
        jdbc.update("INSERT INTO product_variants (id, product_id, name, variant_key) VALUES (?, ?, '25kg', '25kg')", variant, product);
        jdbc.update("INSERT INTO product_listings (id, product_id, variant_id, provider_code, store_host, canonical_url, source_url, extraction_source, extraction_confidence, extracted_at) "
                + "VALUES (?, ?, ?, 'GENERIC', 'shop.example', 'https://shop.example/p', 'https://shop.example/p', 'JSON_LD', 0.9, now())", listing, product, variant);
        jdbc.update("INSERT INTO buying_groups (id, title, variant_id, listing_id, organizer_id, status, target_quantity, currency, starts_at, deadline, fulfillment_type, pickup_location) "
                + "VALUES (?, 'Legacy group', ?, ?, ?, 'FUNDED', 20, 'RWF', now() - interval '3 days', now() - interval '1 day', 'PICKUP', 'Kigali')", group, variant, listing, organizer);

        inFlight = intent(group, user("inflight"), "REQUIRES_PAYMENT", "RWF", "5000", "sim_pi_inflight");
        paidRwf = intent(group, user("paid-rwf"), "SUCCEEDED", "RWF", "5000", "sim_pi_a");
        UUID txRwf = capture(paidRwf, "RWF", "5000");
        paidUsd = intent(group, user("paid-usd"), "SUCCEEDED", "USD", "12.34", "sim_pi_b");
        capture(paidUsd, "USD", "12.34");
        overPrecise = intent(group, user("overprecise"), "SUCCEEDED", "RWF", "100.5", "sim_pi_c");     // RWF has no minor units: cannot be a real RWF amount
        capture(overPrecise, "RWF", "100.5");
        refundPartial = UUID.randomUUID();
        jdbc.update("INSERT INTO refunds (id, transaction_id, intent_id, amount, currency, reason, status, idempotency_key, simulated) VALUES (?, ?, ?, 2000, 'RWF', 'TEST', 'SUCCEEDED', 'refund:legacy', true)", refundPartial, txRwf, paidRwf);
    }

    private static BigDecimal net(String account, String currency) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END), 0) FROM ledger_entries WHERE account_code = ? AND currency = ?", BigDecimal.class, account, currency);
    }

    @Test
    void everyMigrationAppliedInOrder_andNothingIsPending() {
        var info = flyway.info();
        assertThat(info.pending()).isEmpty();
        assertThat(info.applied()).extracting(i -> i.getVersion().getVersion()).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12");
        flyway.validate();                                                         // no applied migration was edited
        assertThat(flyway.migrate().migrationsExecuted).as("a second run changes nothing").isZero();
    }

    @Test
    void theOldPaymentStatusNameBecomesPending_andEveryIntentGetsItsFirstAttempt() {
        assertThat(jdbc.queryForObject("SELECT status FROM payment_intents WHERE id = ?", String.class, inFlight)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_intents WHERE status = 'REQUIRES_PAYMENT'", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Long.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_attempts WHERE intent_id = ?", String.class, inFlight)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_attempts WHERE intent_id = ?", String.class, paidRwf)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT attempt FROM payment_intents WHERE id = ?", Integer.class, paidRwf)).isEqualTo(1);
    }

    @Test
    void existingMoneyMovementsAreInTheLedger_balanced_andNeverRounded() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_journals WHERE source_event = 'BACKFILL_V10' AND kind = 'PAYMENT_RECEIPT'", Long.class)).as("RWF 5000 and USD 12.34").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_journals WHERE source_event = 'BACKFILL_V10' AND kind = 'PAYMENT_REFUND'", Long.class)).isEqualTo(1);
        assertThat(net("PROVIDER_CLEARING", "RWF")).as("5000 collected, 2000 sent back; the over-precise 100.5 is not posted").isEqualByComparingTo("3000");
        assertThat(net("PROVIDER_CLEARING", "USD")).isEqualByComparingTo("12.34");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_journals j JOIN payment_transactions t ON t.id = j.payment_transaction_id WHERE t.intent_id = ?", Long.class, overPrecise))
                .as("left for the reconciliation job to report, never silently rounded").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM (SELECT journal_id FROM ledger_entries GROUP BY journal_id HAVING SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) <> 0) x", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT idempotency_key FROM ledger_journals WHERE refund_id = ?", String.class, refundPartial)).isEqualTo("refund:" + refundPartial);
    }

    @Test
    void theLedgerIsImmutableAfterTheUpgrade_andTheGroupListIndexExists() {
        assertThatThrownBy(() -> jdbc.update("UPDATE ledger_entries SET amount = amount + 1")).hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_journals")).hasMessageContaining("immutable");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = 'ix_groups_created'", Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payment_extensions FROM buying_groups LIMIT 1", Integer.class)).as("new group columns have safe defaults on old rows").isZero();
        assertThat(jdbc.queryForObject("SELECT minor_units FROM currencies WHERE code = 'RWF'", Integer.class)).isZero();
    }
}
