package com.bulkmate.ledger;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.Money;
import com.bulkmate.payments.PaymentIntent;
import com.bulkmate.payments.PaymentTransaction;
import com.bulkmate.payments.Refund;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only double-entry ledger. Every posting happens inside the business transaction that caused it (MANDATORY), so the books and the
 * payment/refund/order state commit or roll back together. A posting is idempotent on its key: redelivering an event cannot double-post.
 * The database also enforces balance, currency precision and immutability (V9), so a bug here cannot silently corrupt history.
 */
@Service
@RequiredArgsConstructor
public class LedgerService {
    public enum Kind { PAYMENT_RECEIPT, PAYMENT_REFUND, PAYMENT_REVERSAL, PURCHASE_RECOGNITION, SETTLEMENT, ADJUSTMENT, REVERSAL }

    public static final String PROVIDER_CLEARING = "PROVIDER_CLEARING", PLATFORM_BANK = "PLATFORM_BANK", CUSTOMER_FUNDS = "CUSTOMER_FUNDS",
            SUPPLIER_PAYABLE = "SUPPLIER_PAYABLE", SHARED_COSTS_PAYABLE = "SHARED_COSTS_PAYABLE", PLATFORM_FEE_REVENUE = "PLATFORM_FEE_REVENUE",
            PROVIDER_FEES = "PROVIDER_FEES", PROCUREMENT_VARIANCE = "PROCUREMENT_VARIANCE", RECONCILIATION_ADJUSTMENT = "RECONCILIATION_ADJUSTMENT";

    public record Line(String account, boolean debit, BigDecimal amount) {
        public static Line debit(String account, BigDecimal amount) {
            return new Line(account, true, amount);
        }

        public static Line credit(String account, BigDecimal amount) {
            return new Line(account, false, amount);
        }
    }

    public record Journal(String reference, Kind kind, String currency, UUID groupId, UUID userId, UUID paymentTransactionId, UUID refundId,
                          String providerCode, String providerTransactionId, String sourceEvent, String idempotencyKey, UUID reversesJournalId,
                          String description, boolean simulated, List<Line> lines) {}

    private final JdbcTemplate jdbc;

    /** @return true if posted now, false if this idempotency key had been posted before (nothing changes). */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean post(Journal j) {
        if (j.lines().stream().anyMatch(l -> l.amount().signum() <= 0)) throw new IllegalArgumentException("ledger lines must be positive: " + j.reference());
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("INSERT INTO ledger_journals (id, reference, kind, currency, group_id, user_id, payment_transaction_id, refund_id, provider_code, "
                + "provider_transaction_id, source_event, idempotency_key, reverses_journal_id, description, simulated, correlation_id) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (idempotency_key) DO NOTHING",
                id, j.reference(), j.kind().name(), j.currency(), j.groupId(), j.userId(), j.paymentTransactionId(), j.refundId(), j.providerCode(),
                j.providerTransactionId(), j.sourceEvent(), j.idempotencyKey(), j.reversesJournalId(), j.description(), j.simulated(), MDC.get("requestId"));
        if (inserted == 0) return false;
        int n = 0;
        for (Line l : j.lines()) {
            jdbc.update("INSERT INTO ledger_entries (id, journal_id, line, account_code, direction, amount, currency, group_id, user_id, payment_transaction_id, provider_transaction_id) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), id, ++n, l.account(), l.debit() ? "D" : "C", Money.round(l.amount(), j.currency()),
                    j.currency(), j.groupId(), j.userId(), j.paymentTransactionId(), j.providerTransactionId());
        }
        return true;
    }

    /** Money the provider captured: Dr provider clearing (collected, NOT yet available) / Cr customer funds. Also posted for captures we then refuse. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean postReceipt(PaymentTransaction tx, PaymentIntent intent, String sourceEvent) {
        return post(new Journal("RCPT-" + tx.getId(), Kind.PAYMENT_RECEIPT, tx.getCurrency(), intent.getGroupId(), intent.getUserId(), tx.getId(), null,
                tx.getProviderCode(), tx.getProviderTransactionId(), sourceEvent, "receipt:" + tx.getId(), null,
                "Payment captured by " + tx.getProviderCode(), tx.isSimulated(),
                List.of(Line.debit(PROVIDER_CLEARING, tx.getAmount()), Line.credit(CUSTOMER_FUNDS, tx.getAmount()))));
    }

    /** Money returned to the payer: Dr customer funds / Cr provider clearing. Posted when the provider confirms the refund. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean postRefund(Refund r, PaymentTransaction tx, PaymentIntent intent, String sourceEvent) {
        return post(new Journal("RFND-" + r.getId(), Kind.PAYMENT_REFUND, r.getCurrency(), intent.getGroupId(), intent.getUserId(), tx.getId(), r.getId(),
                tx.getProviderCode(), tx.getProviderTransactionId(), sourceEvent, "refund:" + r.getId(), null,
                "Refund (" + r.getReason() + ")", r.isSimulated(),
                List.of(Line.debit(CUSTOMER_FUNDS, r.getAmount()), Line.credit(PROVIDER_CLEARING, r.getAmount()))));
    }

    /**
     * Corrects a posted journal by posting its mirror image (debits and credits swapped). The original stays untouched; a journal can be
     * reversed once. Used for provider reversals and for discrepancy resolutions.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID reverse(UUID journalId, String reason, String sourceEvent) {
        Map<String, Object> j;
        try {
            j = jdbc.queryForMap("SELECT reference, currency, group_id, user_id, payment_transaction_id, provider_code, provider_transaction_id, simulated, kind FROM ledger_journals WHERE id = ?", journalId);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw ApiException.notFound("Journal");
        }
        if ("REVERSAL".equals(j.get("kind"))) throw ApiException.conflict("CANNOT_REVERSE_REVERSAL", "A reversal cannot itself be reversed; post an adjustment instead");
        List<Line> mirrored = new ArrayList<>();
        jdbc.query("SELECT account_code, direction, amount FROM ledger_entries WHERE journal_id = ? ORDER BY line", rs -> {
            mirrored.add(new Line(rs.getString(1), !"D".equals(rs.getString(2)), rs.getBigDecimal(3)));
        }, journalId);
        String currency = (String) j.get("currency");
        Journal rev = new Journal("REV-" + j.get("reference"), Kind.REVERSAL, currency, (UUID) j.get("group_id"), (UUID) j.get("user_id"), (UUID) j.get("payment_transaction_id"), null,
                (String) j.get("provider_code"), (String) j.get("provider_transaction_id"), sourceEvent, "reversal:" + journalId, journalId,
                "Reversal: " + reason, Boolean.TRUE.equals(j.get("simulated")), mirrored);
        if (!post(rev)) throw ApiException.conflict("ALREADY_REVERSED", "This journal was already reversed");
        return jdbc.queryForObject("SELECT id FROM ledger_journals WHERE idempotency_key = ?", UUID.class, "reversal:" + journalId);
    }
}
