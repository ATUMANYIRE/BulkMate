package com.bulkmate.ledger;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.domain.Money;
import com.bulkmate.ledger.LedgerService.Line;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records a provider settlement exactly as the provider's statement reports it: gross collected, fee withheld, net paid out. Nothing is
 * computed from an assumed fee or timeline. Settling moves money from "collected" (provider clearing) to "available" (platform bank).
 */
@Service
@RequiredArgsConstructor
public class SettlementService {
    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final AuditService audit;

    public record Settlement(UUID id, String providerCode, String currency, BigDecimal gross, BigDecimal fee, BigDecimal net, String providerReference, LocalDate settledOn, boolean simulated, UUID journalId) {}

    @Transactional
    public Settlement record(UUID actor, String providerCode, String currency, BigDecimal gross, BigDecimal fee, String providerReference, LocalDate settledOn, boolean simulated) {
        if (providerCode == null || providerCode.isBlank() || providerReference == null || providerReference.isBlank()) throw ApiException.badRequest("INVALID_SETTLEMENT", "Provider and statement reference are required");
        Integer minor;
        try {
            minor = jdbc.queryForObject("SELECT minor_units FROM currencies WHERE code = ?", Integer.class, currency);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw ApiException.badRequest("UNKNOWN_CURRENCY", "Currency is not supported");
        }
        BigDecimal f = fee == null ? BigDecimal.ZERO : fee;
        if (gross == null || gross.signum() <= 0 || f.signum() < 0 || f.compareTo(gross) >= 0) throw ApiException.badRequest("INVALID_SETTLEMENT", "Gross must be positive and the fee must be below it");
        if (gross.scale() > minor || f.scale() > minor) throw ApiException.badRequest("INVALID_SETTLEMENT", currency + " has " + minor + " decimal places");
        gross = Money.round(gross, currency);
        f = Money.round(f, currency);
        BigDecimal net = gross.subtract(f);
        // serialise settlements per currency so two concurrent ones cannot both pass the balance check
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> { }, "settlement:" + currency);
        BigDecimal collected = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END), 0) FROM ledger_entries WHERE account_code = 'PROVIDER_CLEARING' AND currency = ?",
                BigDecimal.class, currency);
        if (collected.compareTo(gross) < 0) throw ApiException.conflict("EXCEEDS_COLLECTED", "The statement settles more than the ledger shows as collected (" + collected.toPlainString() + " " + currency + ")");
        if (jdbc.queryForObject("SELECT count(*) FROM settlements WHERE provider_code = ? AND provider_reference = ?", Long.class, providerCode, providerReference) > 0) {
            throw ApiException.conflict("DUPLICATE_SETTLEMENT", "This statement reference was already recorded");
        }
        UUID id = UUID.randomUUID();
        List<Line> lines = new java.util.ArrayList<>();
        lines.add(Line.debit(LedgerService.PLATFORM_BANK, net));
        if (f.signum() > 0) lines.add(Line.debit(LedgerService.PROVIDER_FEES, f));
        lines.add(Line.credit(LedgerService.PROVIDER_CLEARING, gross));
        ledger.post(new LedgerService.Journal("STLM-" + id, LedgerService.Kind.SETTLEMENT, currency, null, null, null, null, providerCode, providerReference,
                "settlement:" + actor, "settlement:" + providerCode + ":" + providerReference, null, "Settlement " + providerReference, simulated, lines));
        UUID journal = jdbc.queryForObject("SELECT id FROM ledger_journals WHERE idempotency_key = ?", UUID.class, "settlement:" + providerCode + ":" + providerReference);
        jdbc.update("INSERT INTO settlements (id, provider_code, currency, gross_amount, fee_amount, net_amount, provider_reference, settled_on, simulated, journal_id, recorded_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, providerCode, currency, gross, f, net, providerReference, java.sql.Date.valueOf(settledOn), simulated, journal, actor);
        audit.record(actor, "SETTLEMENT_RECORDED", "Settlement", id, Map.of("provider", providerCode, "currency", currency, "gross", gross.toPlainString(), "fee", f.toPlainString()));
        return new Settlement(id, providerCode, currency, gross, f, net, providerReference, settledOn, simulated, journal);
    }

    @Transactional(readOnly = true)
    public List<Settlement> list(int limit, int offset) {
        return jdbc.query("SELECT id, provider_code, currency, gross_amount, fee_amount, net_amount, provider_reference, settled_on, simulated, journal_id FROM settlements ORDER BY settled_on DESC, created_at DESC LIMIT ? OFFSET ?",
                (rs, i) -> new Settlement(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getString(7), rs.getDate(8).toLocalDate(), rs.getBoolean(9), rs.getObject(10, UUID.class)),
                limit, offset);
    }
}
