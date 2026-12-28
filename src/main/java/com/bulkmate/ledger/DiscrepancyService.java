package com.bulkmate.ledger;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records disagreements between our payment records, the provider and the ledger. Opening one never changes a payment, refund or
 * ledger row: a person decides, and a decision that moves money is itself a compensating ledger journal.
 */
@Service
@RequiredArgsConstructor
public class DiscrepancyService {
    private static final Logger log = LoggerFactory.getLogger(DiscrepancyService.class);
    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final AuditService audit;
    private final MeterRegistry metrics;
    private final Clock clock;

    public record Finding(String kind, String severity, String dedupeKey, UUID intentId, UUID transactionId, UUID refundId, UUID groupId, String providerCode,
                          String providerReference, BigDecimal expected, BigDecimal actual, String currency, String detail) {
        public static Finding of(String kind, String severity, String dedupeKey, String detail) {
            return new Finding(kind, severity, dedupeKey, null, null, null, null, null, null, null, null, null, detail);
        }

        public Finding forIntent(UUID intentId, UUID groupId, String providerCode, String providerReference) {
            return new Finding(kind, severity, dedupeKey, intentId, transactionId, refundId, groupId, providerCode, providerReference, expected, actual, currency, detail);
        }

        public Finding amounts(BigDecimal expected, BigDecimal actual, String currency) {
            return new Finding(kind, severity, dedupeKey, intentId, transactionId, refundId, groupId, providerCode, providerReference, expected, actual, currency, detail);
        }

        public Finding forTransaction(UUID transactionId, UUID refundId) {
            return new Finding(kind, severity, dedupeKey, intentId, transactionId, refundId, groupId, providerCode, providerReference, expected, actual, currency, detail);
        }
    }

    public record Row(UUID id, String kind, String severity, String status, UUID intentId, UUID transactionId, UUID refundId, UUID groupId, String providerCode,
                      String providerReference, BigDecimal expectedAmount, BigDecimal actualAmount, String currency, String detail, Instant detectedAt,
                      Instant resolvedAt, UUID resolvedBy, String resolution, UUID resolutionJournalId) {}

    /** @return true if newly recorded, false if the same finding is already on file. */
    @Transactional
    public boolean open(Finding f) {
        int n = jdbc.update("INSERT INTO reconciliation_discrepancies (id, kind, severity, dedupe_key, intent_id, transaction_id, refund_id, group_id, provider_code, provider_reference, "
                + "expected_amount, actual_amount, currency, detail, correlation_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (dedupe_key) DO NOTHING",
                UUID.randomUUID(), f.kind(), f.severity(), f.dedupeKey(), f.intentId(), f.transactionId(), f.refundId(), f.groupId(), f.providerCode(), f.providerReference(),
                f.expected(), f.actual(), f.currency(), f.detail() == null ? null : f.detail().substring(0, Math.min(400, f.detail().length())), MDC.get("requestId"));
        if (n == 1) {
            metrics.counter("bulkmate.reconciliation.discrepancies", "kind", f.kind(), "severity", f.severity()).increment();
            log.warn("Reconciliation discrepancy opened: {} ({})", f.kind(), f.severity());
        }
        return n == 1;
    }

    private static final String SELECT = "SELECT id, kind, severity, status, intent_id, transaction_id, refund_id, group_id, provider_code, provider_reference, expected_amount, "
            + "actual_amount, currency, detail, detected_at, resolved_at, resolved_by, resolution, resolution_journal_id FROM reconciliation_discrepancies";

    private static final RowMapper<Row> ROW = (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("severity"), rs.getString("status"),
            rs.getObject("intent_id", UUID.class), rs.getObject("transaction_id", UUID.class), rs.getObject("refund_id", UUID.class), rs.getObject("group_id", UUID.class),
            rs.getString("provider_code"), rs.getString("provider_reference"), rs.getBigDecimal("expected_amount"), rs.getBigDecimal("actual_amount"), rs.getString("currency"),
            rs.getString("detail"), rs.getTimestamp("detected_at").toInstant(), ts(rs.getTimestamp("resolved_at")), rs.getObject("resolved_by", UUID.class),
            rs.getString("resolution"), rs.getObject("resolution_journal_id", UUID.class));

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    @Transactional(readOnly = true)
    public List<Row> list(String status, int limit, int offset) {
        return jdbc.query(SELECT + " WHERE (?::text IS NULL OR status = ?) ORDER BY detected_at DESC, id LIMIT ? OFFSET ?", ROW, status, status, limit, offset);
    }

    @Transactional(readOnly = true)
    public long count(String status) {
        return jdbc.queryForObject("SELECT count(*) FROM reconciliation_discrepancies WHERE (?::text IS NULL OR status = ?)", Long.class, status, status);
    }

    @Transactional
    public Row acknowledge(UUID actor, UUID id) {
        Row r = get(id);
        if (!"OPEN".equals(r.status())) throw ApiException.conflict("DISCREPANCY_NOT_OPEN", "Discrepancy is " + r.status());
        jdbc.update("UPDATE reconciliation_discrepancies SET status = 'ACKNOWLEDGED' WHERE id = ?", id);
        audit.record(actor, "DISCREPANCY_ACKNOWLEDGED", "ReconciliationDiscrepancy", id, Map.of("kind", r.kind()));
        return get(id);
    }

    /**
     * Closes a discrepancy with a written resolution. If {@code reverseJournalId} is given, the resolution is a compensating journal that
     * mirrors that journal; the original journal and every payment/refund row stay exactly as they were.
     */
    @Transactional
    public Row resolve(UUID actor, UUID id, String resolution, UUID reverseJournalId) {
        Row r = get(id);
        if ("RESOLVED".equals(r.status())) throw ApiException.conflict("DISCREPANCY_RESOLVED", "Already resolved");
        if (resolution == null || resolution.isBlank()) throw ApiException.badRequest("RESOLUTION_REQUIRED", "Explain how this was resolved");
        UUID journal = reverseJournalId == null ? null : ledger.reverse(reverseJournalId, "discrepancy " + id + ": " + resolution, "discrepancy:" + id);
        jdbc.update("UPDATE reconciliation_discrepancies SET status = 'RESOLVED', resolved_at = ?, resolved_by = ?, resolution = ?, resolution_journal_id = ? WHERE id = ?",
                Timestamp.from(Instant.now(clock)), actor, resolution.substring(0, Math.min(400, resolution.length())), journal, id);
        audit.record(actor, "DISCREPANCY_RESOLVED", "ReconciliationDiscrepancy", id, Map.of("kind", r.kind(), "compensated", journal != null));
        return get(id);
    }

    private Row get(UUID id) {
        return jdbc.query(SELECT + " WHERE id = ?", ROW, id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Discrepancy"));
    }
}
