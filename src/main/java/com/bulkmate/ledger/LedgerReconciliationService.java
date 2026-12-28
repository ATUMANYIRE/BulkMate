package com.bulkmate.ledger;

import com.bulkmate.common.settings.PlatformSettingsService;
import com.bulkmate.ledger.DiscrepancyService.Finding;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Internal consistency checks between payments, refunds, purchase orders and the ledger. It only reads and opens discrepancy records:
 * it never edits a payment, refund or journal. Provider-vs-internal comparison is done per intent by PaymentReconciliationService.
 * Facts that pre-date the ledger (V9 cut-over) are backfilled by V10, except purchase recognition, which is only checked from the cut-over on.
 */
@Service
@RequiredArgsConstructor
public class LedgerReconciliationService {
    private static final Logger log = LoggerFactory.getLogger(LedgerReconciliationService.class);
    private static final int LIMIT = 200;
    private final JdbcTemplate jdbc;
    private final DiscrepancyService discrepancies;
    private final PlatformSettingsService settings;

    public record Report(int missingReceipts, int missingRefundPostings, int stuckRefunds, int failedRefunds, int missingRecognitions, int supplierMismatches, int imbalances) {
        public int total() {
            return missingReceipts + missingRefundPostings + stuckRefunds + failedRefunds + missingRecognitions + supplierMismatches + imbalances;
        }
    }

    public Report run() {
        int receipts = 0, refundPostings = 0, stuck = 0, failed = 0, recognitions = 0, suppliers = 0, imbalances = 0;

        for (Map<String, Object> r : jdbc.queryForList("SELECT t.id, t.intent_id, t.amount, t.currency, t.provider_code, t.provider_transaction_id, i.group_id FROM payment_transactions t "
                + "JOIN payment_intents i ON i.id = t.intent_id WHERE t.status IN ('SUCCEEDED', 'REJECTED') AND NOT EXISTS "
                + "(SELECT 1 FROM ledger_journals j WHERE j.payment_transaction_id = t.id AND j.kind = 'PAYMENT_RECEIPT') ORDER BY t.created_at LIMIT " + LIMIT)) {
            if (discrepancies.open(new Finding("LEDGER_MISSING_RECEIPT", "HIGH", "missing-receipt:" + r.get("id"), (java.util.UUID) r.get("intent_id"), (java.util.UUID) r.get("id"), null,
                    (java.util.UUID) r.get("group_id"), (String) r.get("provider_code"), (String) r.get("provider_transaction_id"), null, (BigDecimal) r.get("amount"),
                    (String) r.get("currency"), "A captured payment has no receipt journal"))) receipts++;
        }
        for (Map<String, Object> r : jdbc.queryForList("SELECT r.id, r.intent_id, r.transaction_id, r.amount, r.currency, i.group_id FROM refunds r JOIN payment_intents i ON i.id = r.intent_id "
                + "WHERE r.status = 'SUCCEEDED' AND NOT EXISTS (SELECT 1 FROM ledger_journals j WHERE j.refund_id = r.id AND j.kind = 'PAYMENT_REFUND') ORDER BY r.created_at LIMIT " + LIMIT)) {
            if (discrepancies.open(new Finding("LEDGER_MISSING_REFUND", "HIGH", "missing-refund:" + r.get("id"), (java.util.UUID) r.get("intent_id"), (java.util.UUID) r.get("transaction_id"),
                    (java.util.UUID) r.get("id"), (java.util.UUID) r.get("group_id"), null, null, null, (BigDecimal) r.get("amount"), (String) r.get("currency"),
                    "A completed refund has no refund journal"))) refundPostings++;
        }
        int stuckMinutes = settings.integer("payments.refund_stuck_minutes", 60);
        for (Map<String, Object> r : jdbc.queryForList("SELECT r.id, r.intent_id, r.transaction_id, r.amount, r.currency, i.group_id FROM refunds r JOIN payment_intents i ON i.id = r.intent_id "
                + "WHERE r.status = 'PENDING' AND r.created_at < now() - make_interval(mins => ?) ORDER BY r.created_at LIMIT " + LIMIT, stuckMinutes)) {
            if (discrepancies.open(new Finding("REFUND_STUCK", "MEDIUM", "refund-stuck:" + r.get("id"), (java.util.UUID) r.get("intent_id"), (java.util.UUID) r.get("transaction_id"),
                    (java.util.UUID) r.get("id"), (java.util.UUID) r.get("group_id"), null, null, null, (BigDecimal) r.get("amount"), (String) r.get("currency"),
                    "Refund has been pending for more than " + stuckMinutes + " minutes"))) stuck++;
        }
        for (Map<String, Object> r : jdbc.queryForList("SELECT r.id, r.intent_id, r.transaction_id, r.amount, r.currency, i.group_id FROM refunds r JOIN payment_intents i ON i.id = r.intent_id "
                + "WHERE r.status = 'FAILED' ORDER BY r.created_at LIMIT " + LIMIT)) {
            if (discrepancies.open(new Finding("REFUND_FAILED", "HIGH", "refund-failed:" + r.get("id"), (java.util.UUID) r.get("intent_id"), (java.util.UUID) r.get("transaction_id"),
                    (java.util.UUID) r.get("id"), (java.util.UUID) r.get("group_id"), null, null, null, (BigDecimal) r.get("amount"), (String) r.get("currency"),
                    "Refund failed at the provider; the participant has not been paid back"))) failed++;
        }
        // purchase recognised for what the supplier confirmed (checked from the ledger cut-over; earlier groups have no recognition journal)
        for (Map<String, Object> r : jdbc.queryForList("SELECT po.id, po.group_id FROM purchase_orders po WHERE po.status = 'PURCHASED' AND po.purchased_quantity > 0 AND po.created_at >= "
                + "(SELECT installed_on FROM flyway_schema_history WHERE version = '9') AND NOT EXISTS (SELECT 1 FROM ledger_journals j WHERE j.idempotency_key = 'recognition:' || po.id) "
                + "AND EXISTS (SELECT 1 FROM orders o WHERE o.group_id = po.group_id AND o.status NOT IN ('REFUNDED', 'CANCELLED')) ORDER BY po.created_at LIMIT " + LIMIT)) {
            // a group that is still distributing has no recognition yet; only flag once it is past that stage
            Boolean settled = jdbc.queryForObject("SELECT status IN ('COMPLETED') FROM buying_groups WHERE id = ?", Boolean.class, r.get("group_id"));
            if (Boolean.TRUE.equals(settled) && discrepancies.open(Finding.of("LEDGER_MISSING_RECOGNITION", "HIGH", "missing-recognition:" + r.get("id"), "Completed group has no purchase recognition journal")
                    .forIntent(null, (java.util.UUID) r.get("group_id"), null, null))) recognitions++;
        }
        // supplier obligation: what we recognised as payable must equal what the confirmed purchase order says we owe
        for (Map<String, Object> r : jdbc.queryForList("SELECT po.id, po.group_id, po.currency, ROUND(po.unit_cost * po.purchased_quantity, c.minor_units) AS expected, "
                + "COALESCE(SUM(e.amount), 0) AS actual FROM purchase_orders po JOIN currencies c ON c.code = po.currency JOIN ledger_journals j ON j.idempotency_key = 'recognition:' || po.id "
                + "JOIN ledger_entries e ON e.journal_id = j.id AND e.account_code = 'SUPPLIER_PAYABLE' AND e.direction = 'C' GROUP BY po.id, po.group_id, po.currency, po.unit_cost, po.purchased_quantity, c.minor_units "
                + "HAVING ROUND(po.unit_cost * po.purchased_quantity, c.minor_units) <> COALESCE(SUM(e.amount), 0) LIMIT " + LIMIT)) {
            if (discrepancies.open(Finding.of("SUPPLIER_OBLIGATION_MISMATCH", "HIGH", "supplier-obligation:" + r.get("id"), "Recognised supplier payable differs from the confirmed purchase order")
                    .forIntent(null, (java.util.UUID) r.get("group_id"), null, null).amounts((BigDecimal) r.get("expected"), (BigDecimal) r.get("actual"), (String) r.get("currency")))) suppliers++;
        }
        // cannot happen while the V9 triggers are in place; checked so that a dropped trigger or a manual database change is noticed
        // shortcut: full scan of ledger_entries every run (616 ms at 392k entries, grows linearly), see docs/PERFORMANCE.md; bound it to recent journals once the ledger holds millions of rows
        for (Map<String, Object> r : jdbc.queryForList("SELECT journal_id, SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) AS diff FROM ledger_entries GROUP BY journal_id "
                + "HAVING SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) <> 0 LIMIT " + LIMIT)) {
            if (discrepancies.open(Finding.of("LEDGER_IMBALANCE", "HIGH", "imbalance:" + r.get("journal_id"), "Journal " + r.get("journal_id") + " is unbalanced by " + r.get("diff")))) imbalances++;
        }
        Report rep = new Report(receipts, refundPostings, stuck, failed, recognitions, suppliers, imbalances);
        if (rep.total() > 0) log.warn("Ledger reconciliation opened {} new discrepancies: {}", rep.total(), rep);
        return rep;
    }

    /** Balance per account and currency, with collected (provider clearing) kept apart from available (settled platform bank). */
    public List<Map<String, Object>> balances() {
        return jdbc.queryForList("SELECT e.account_code AS account, a.type, e.currency, SUM(CASE WHEN e.direction = 'D' THEN e.amount ELSE -e.amount END) AS debit_minus_credit "
                + "FROM ledger_entries e JOIN ledger_accounts a ON a.code = e.account_code GROUP BY e.account_code, a.type, e.currency ORDER BY e.account_code, e.currency");
    }
}
