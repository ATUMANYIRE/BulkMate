package com.bulkmate.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.suppliers.SimulatedSupplierProvider.Mode;
import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

/** Double-entry ledger, reconciliation and settlement on real PostgreSQL. All money here is simulated and flagged as such. */
class LedgerIT extends FlowSupport {
    @Autowired TransactionTemplate tx;
    @Autowired LedgerService ledgerService;

    /** Net (debits minus credits) of one account for one group. */
    private BigDecimal net(UUID group, String account) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END), 0) FROM ledger_entries WHERE group_id = ? AND account_code = ?", BigDecimal.class, group, account);
    }

    private BigDecimal netAll(String account, String currency) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END), 0) FROM ledger_entries WHERE account_code = ? AND currency = ?", BigDecimal.class, account, currency);
    }

    private long unbalancedJournals() {
        return count("SELECT count(*) FROM (SELECT journal_id FROM ledger_entries GROUP BY journal_id HAVING SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) <> 0) x");
    }

    @Test
    void receiptsAndRefundsAreBalancedIdempotentAndFlaggedSimulated() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID group = openGroup(organizer, variant(), 40);
        UUID ca = joined(a, group, 25), cb = joined(b, group, 15);
        BigDecimal paidA = at(commitment(a, ca), "/cost/total");
        payOk(a, ca);
        assertThat(net(group, "PROVIDER_CLEARING")).as("collected, not yet available").isEqualByComparingTo(paidA);
        assertThat(net(group, "CUSTOMER_FUNDS")).isEqualByComparingTo(paidA.negate());
        assertThat(net(group, "PLATFORM_BANK")).as("nothing is available until a settlement is recorded").isEqualByComparingTo("0");
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE group_id = ? AND simulated = false", group)).isZero();

        // a second capture for an intent that is already paid is receipted (the money arrived) and refunded (we do not keep it): books stay flat
        long before = count("SELECT count(*) FROM ledger_journals WHERE group_id = ?", group);
        pay(a, ca, "SUCCESS");
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE group_id = ?", group)).as("receipt + refund of the duplicate").isEqualTo(before + 2);
        assertThat(net(group, "PROVIDER_CLEARING")).isEqualByComparingTo(paidA);

        // the very same callback delivered twice is recognised by its event id and posts nothing the second time
        UUID intent = intentOf(a, ca);
        String ref = jdbc.queryForObject("SELECT provider_reference FROM payment_intents WHERE id = ?", String.class, intent);
        var ev = simPay.signedEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), "payment.succeeded", ref, "sim_tx_replayed_" + UUID.randomUUID().toString().substring(0, 8), paidA, "USD", null);
        for (int i = 0; i < 2; i++) assertThat(api.rawPost("/api/v1/payments/webhooks/SIMULATED", new String(ev.body(), java.nio.charset.StandardCharsets.UTF_8), Map.of("x-bulkmate-signature", ev.signature())).status()).isEqualTo(200);
        long afterReplay = count("SELECT count(*) FROM ledger_journals WHERE group_id = ?", group);
        assertThat(afterReplay).isEqualTo(before + 4);
        assertThat(net(group, "PROVIDER_CLEARING")).isEqualByComparingTo(paidA);

        clock.advance(Duration.ofHours(25));
        lifecycle.processPaymentDeadlines();                                        // b never paid: group fails, a is refunded
        assertThat(groupStatus(group)).isEqualTo("FAILED");
        assertThat(net(group, "PROVIDER_CLEARING")).as("everything collected went back").isEqualByComparingTo("0");
        assertThat(net(group, "CUSTOMER_FUNDS")).isEqualByComparingTo("0");
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE group_id = ? AND kind = 'PAYMENT_REFUND' AND description LIKE '%GROUP_FAILED%'", group)).isEqualTo(1);
        assertThat(unbalancedJournals()).isZero();
        lifecycle.processPaymentDeadlines();
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE group_id = ?", group)).as("re-running changes nothing").isEqualTo(afterReplay + 1);
    }

    @Test
    void theDatabaseRefusesUnbalancedMutatedOrImpreciseEntries() {
        UUID j = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO ledger_journals (id, reference, kind, currency, source_event, idempotency_key, simulated) VALUES (?, ?, 'ADJUSTMENT', 'USD', 't', ?, true)", j, "T-" + j, "t:" + j);
            jdbc.update("INSERT INTO ledger_entries (id, journal_id, line, account_code, direction, amount, currency) VALUES (?, ?, 1, 'PLATFORM_BANK', 'D', 10.00, 'USD')", UUID.randomUUID(), j);
        })).as("a one-sided journal cannot commit").isInstanceOf(DataAccessException.class);
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE id = ?", j)).isZero();

        UUID k = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO ledger_journals (id, reference, kind, currency, source_event, idempotency_key, simulated) VALUES (?, ?, 'ADJUSTMENT', 'RWF', 't', ?, true)", k, "T-" + k, "t:" + k);
            jdbc.update("INSERT INTO ledger_entries (id, journal_id, line, account_code, direction, amount, currency) VALUES (?, ?, 1, 'PLATFORM_BANK', 'D', 10.50, 'RWF')", UUID.randomUUID(), k);
            jdbc.update("INSERT INTO ledger_entries (id, journal_id, line, account_code, direction, amount, currency) VALUES (?, ?, 2, 'CUSTOMER_FUNDS', 'C', 10.50, 'RWF')", UUID.randomUUID(), k);
        })).as("RWF has no minor units: half a franc is not an amount").isInstanceOf(DataAccessException.class);

        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 10);
        payOk(a, joined(a, group, 10));
        UUID anyEntry = jdbc.queryForObject("SELECT id FROM ledger_entries WHERE group_id = ? LIMIT 1", UUID.class, group);
        assertThatThrownBy(() -> jdbc.update("UPDATE ledger_entries SET amount = amount + 1 WHERE id = ?", anyEntry)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_entries WHERE id = ?", anyEntry)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_journals")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE ledger_entries")).isInstanceOf(DataAccessException.class);
    }

    @Test
    void currencyPrecisionTableAgreesWithTheJdk() {
        jdbc.query("SELECT code, minor_units FROM currencies", rs -> {
            assertThat(Currency.getInstance(rs.getString(1)).getDefaultFractionDigits()).as(rs.getString(1)).isEqualTo(rs.getInt(2));
        });
        assertThat(jdbc.queryForObject("SELECT minor_units FROM currencies WHERE code = 'RWF'", Integer.class)).isZero();
    }

    @Test
    void aReversalIsACompensatingJournalAndOnlyHappensOnce() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 10);
        UUID ca = joined(a, group, 10);
        payOk(a, ca);
        UUID receipt = jdbc.queryForObject("SELECT id FROM ledger_journals WHERE group_id = ? AND kind = 'PAYMENT_RECEIPT'", UUID.class, group);
        BigDecimal paid = net(group, "PROVIDER_CLEARING");
        UUID rev = tx.execute(s -> ledgerService.reverse(receipt, "test", "test"));
        assertThat(net(group, "PROVIDER_CLEARING")).as("original untouched, mirror posted").isEqualByComparingTo("0");
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE id = ? AND reverses_journal_id = ?", rev, receipt)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ledger_entries WHERE journal_id = ?", receipt)).isEqualTo(2);
        assertThat(paid.signum()).isPositive();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> ledgerService.reverse(receipt, "again", "test"))).hasMessageContaining("already reversed");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> ledgerService.reverse(rev, "a reversal of a reversal", "test"))).isNotNull();
    }

    @Test
    void reconciliationOpensEachDiscrepancyOnceAndOnlyASuperAdminResolvesIt() {
        TestUser admin = admin(), sup = superAdmin(), organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 10);
        UUID ca = joined(a, group, 10);
        payOk(a, ca);
        // a captured payment the ledger never heard about (e.g. restored from an old backup)
        UUID intent = intentOf(a, ca);
        UUID tx2 = UUID.randomUUID();
        jdbc.update("INSERT INTO payment_transactions (id, intent_id, provider_code, provider_transaction_id, amount, currency, status, simulated) SELECT ?, id, provider_code, 'orphan_' || id, 5.00, currency, 'SUCCEEDED', true FROM payment_intents WHERE id = ?", tx2, intent);

        Res first = api.post(admin, "/api/v1/admin/reconciliation/run", null);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        assertThat(first.json().path("missingReceipts").asInt()).isGreaterThanOrEqualTo(1);
        Res again = api.post(admin, "/api/v1/admin/reconciliation/run", null);
        assertThat(again.json().path("missingReceipts").asInt()).as("the same finding is not opened twice").isZero();
        assertThat(count("SELECT count(*) FROM reconciliation_discrepancies WHERE kind = 'LEDGER_MISSING_RECEIPT' AND transaction_id = ?", tx2)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE id = ? AND status = 'SUCCEEDED'", tx2)).as("reconciliation never edits payment history").isEqualTo(1);

        UUID d = jdbc.queryForObject("SELECT id FROM reconciliation_discrepancies WHERE transaction_id = ?", UUID.class, tx2);
        assertThat(api.post(admin, "/api/v1/admin/reconciliation/discrepancies/" + d + "/resolve", Map.of("resolution", "checked")).status()).as("ADMIN may not resolve").isEqualTo(403);
        assertThat(api.post(admin, "/api/v1/admin/reconciliation/discrepancies/" + d + "/acknowledge", null).str("status")).isEqualTo("ACKNOWLEDGED");
        Res done = api.post(sup, "/api/v1/admin/reconciliation/discrepancies/" + d + "/resolve", Map.of("resolution", "Test row removed from scope"));
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(done.str("status")).isEqualTo("RESOLVED");
        assertThat(api.post(sup, "/api/v1/admin/reconciliation/discrepancies/" + d + "/resolve", Map.of("resolution", "again")).status()).isEqualTo(409);
        jdbc.update("UPDATE payment_transactions SET status = 'FAILED' WHERE id = ?", tx2);        // keep the shared database free of open findings for other classes
    }

    @Test
    void settlementMovesMoneyFromCollectedToAvailableAndCannotOvershoot() {
        TestUser sup = superAdmin(), admin = admin(), organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 10);
        UUID ca = joined(a, group, 10);
        payOk(a, ca);
        BigDecimal collected = netAll("PROVIDER_CLEARING", "USD"), bank = netAll("PLATFORM_BANK", "USD"), fees = netAll("PROVIDER_FEES", "USD");
        String ref = "stmt-" + UUID.randomUUID();
        Map<String, Object> body = Map.of("providerCode", "SIMULATED", "currency", "USD", "grossAmount", "10.00", "feeAmount", "0.25", "providerReference", ref, "settledOn", "2026-12-01");

        assertThat(api.post(admin, "/api/v1/admin/settlements", body).status()).as("recording money movements is SUPER_ADMIN only").isEqualTo(403);
        Res ok = api.post(sup, "/api/v1/admin/settlements", body);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        assertThat(netAll("PROVIDER_CLEARING", "USD")).isEqualByComparingTo(collected.subtract(new BigDecimal("10.00")));
        assertThat(netAll("PLATFORM_BANK", "USD")).as("available = gross minus the fee on the statement").isEqualByComparingTo(bank.add(new BigDecimal("9.75")));
        assertThat(netAll("PROVIDER_FEES", "USD")).isEqualByComparingTo(fees.add(new BigDecimal("0.25")));
        assertThat(api.post(sup, "/api/v1/admin/settlements", body).status()).as("same statement twice").isEqualTo(409);
        Res tooMuch = api.post(sup, "/api/v1/admin/settlements", Map.of("providerCode", "SIMULATED", "currency", "USD", "grossAmount", "99999999.00", "providerReference", "big-" + ref, "settledOn", "2026-12-01"));
        assertThat(tooMuch.status()).isEqualTo(409);
        assertThat(tooMuch.json().path("code").asText()).isEqualTo("EXCEEDS_COLLECTED");
        assertThat(api.post(sup, "/api/v1/admin/settlements", Map.of("providerCode", "SIMULATED", "currency", "USD", "grossAmount", "10.00", "feeAmount", "10.00", "providerReference", "fee-" + ref, "settledOn", "2026-12-01")).status()).isEqualTo(400);
        assertThat(api.post(sup, "/api/v1/admin/settlements", Map.of("providerCode", "SIMULATED", "currency", "USD", "grossAmount", "1.005", "providerReference", "dec-" + ref, "settledOn", "2026-12-01")).status()).as("USD has two decimals").isEqualTo(400);
        assertThat(unbalancedJournals()).isZero();
        Res bal = api.get(admin, "/api/v1/admin/ledger/balances");
        assertThat(bal.status()).isEqualTo(200);
        assertThat(bal.json().isArray()).isTrue();
    }

    @Test
    void theRefundCapIsEnforcedByTheDatabaseToo() {
        TestUser organizer = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID group = openGroup(organizer, variant(), 10);
        UUID ca = joined(a, group, 10);
        payOk(a, ca);
        UUID intent = intentOf(a, ca);
        UUID txId = jdbc.queryForObject("SELECT id FROM payment_transactions WHERE intent_id = ? AND status = 'SUCCEEDED'", UUID.class, intent);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO refunds (id, transaction_id, intent_id, amount, currency, reason, status, idempotency_key, simulated) "
                + "SELECT ?, t.id, t.intent_id, t.amount + 0.01, t.currency, 'TEST', 'PENDING', ?, true FROM payment_transactions t WHERE t.id = ?", UUID.randomUUID(), "cap-" + UUID.randomUUID(), txId))
                .as("more than was captured").isInstanceOf(DataAccessException.class);
    }

    @Test
    void purchaseIsRecognisedFromTheConfirmedSupplierCostAndCustomerFundsNetToZero() {
        TestUser admin = admin(), organizer = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID variant = variant();
        UUID group = openGroup(organizer, variant, 100);
        Supplier s = activeSupplier(admin, variant, "SIMULATED");
        assertThat(api.post(organizer, "/api/v1/groups/" + group + "/quotes/" + quote(s, group, "20.00", "1", "10.00").id() + "/accept", null).status()).isEqualTo(200);
        simSupplier.script(group, Mode.SHORT_SUPPLY, 80);
        UUID ca = joined(a, group, 60), cb = joined(b, group, 40);
        payOk(a, ca);
        payOk(b, cb);
        assertThat(groupStatus(group)).isEqualTo("DISTRIBUTING");

        BigDecimal confirmedGoods = jdbc.queryForObject("SELECT ROUND(unit_cost * purchased_quantity, 2) FROM purchase_orders WHERE group_id = ? AND status = 'PURCHASED'", BigDecimal.class, group);
        BigDecimal confirmedShared = jdbc.queryForObject("SELECT COALESCE(shared_cost, 0) FROM purchase_orders WHERE group_id = ? AND status = 'PURCHASED'", BigDecimal.class, group);
        assertThat(net(group, "SUPPLIER_PAYABLE")).as("owed for what was actually bought, at the confirmed unit cost").isEqualByComparingTo(confirmedGoods.negate());
        assertThat(net(group, "SHARED_COSTS_PAYABLE")).isEqualByComparingTo(confirmedShared.negate());
        assertThat(net(group, "PLATFORM_FEE_REVENUE").negate().signum()).isPositive();
        assertThat(net(group, "CUSTOMER_FUNDS")).as("what participants paid is either recognised or refunded, nothing is left over").isEqualByComparingTo("0");
        assertThat(net(group, "PROVIDER_CLEARING").signum()).as("what was kept is still collected-not-settled").isPositive();
        assertThat(count("SELECT count(*) FROM ledger_journals WHERE group_id = ? AND kind = 'PURCHASE_RECOGNITION'", group)).isEqualTo(1);
        assertThat(unbalancedJournals()).isZero();
        assertThat(api.get(admin, "/api/v1/admin/ledger/journals?groupId=" + group).json().size()).as("receipts + refund + recognition are listed").isGreaterThanOrEqualTo(4);
    }
}
