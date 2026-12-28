package com.bulkmate.outbox;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * All SQL for outbox_events. Every state change is one statement, so it is atomic without an open transaction; the claim uses
 * FOR UPDATE SKIP LOCKED so concurrent workers (threads or instances) never receive the same row. Completion, retry and dead-letter
 * are fenced by the attempt number: a worker whose lease was taken over by another cannot overwrite the new owner's outcome.
 */
@Repository
@RequiredArgsConstructor
public class OutboxStore {
    private final JdbcTemplate jdbc;

    public record Claimed(OutboxEvent event, boolean recoveredFromExpiredLease) {}

    public record Row(UUID id, String type, String aggregateType, String aggregateId, int schemaVersion, OutboxStatus status, int attempts,
                      Instant availableAt, Instant lastAttemptAt, String lastError, String lastErrorDetail, Instant processedAt, String correlationId,
                      Instant createdAt) {}

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    /** Joins the caller's transaction (JdbcTemplate uses the transaction-bound connection), so the row commits or rolls back with it. */
    public boolean insert(UUID id, String type, String aggregateType, String aggregateId, String payloadJson, int version, String dedupeKey,
                          Instant availableAt, String correlationId) {
        return jdbc.update("INSERT INTO outbox_events (id, event_type, aggregate_type, aggregate_id, payload, schema_version, dedupe_key, available_at, correlation_id) "
                + "VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?) ON CONFLICT DO NOTHING", id, type, aggregateType, aggregateId, payloadJson, version, dedupeKey,
                ts(availableAt), correlationId) == 1;
    }

    /** Claims up to {@code limit} due events, or events whose lease expired (their worker died), and leases them to {@code worker}. */
    public List<Claimed> claim(String worker, int limit, Instant now, Duration lease) {
        if (limit <= 0) return List.of();
        return jdbc.query("""
                WITH picked AS (
                    SELECT id, status AS prev FROM outbox_events
                    WHERE (status IN ('PENDING', 'RETRY') AND available_at <= ?) OR (status = 'PROCESSING' AND lease_expires_at <= ?)
                    ORDER BY available_at, created_at
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED)
                UPDATE outbox_events e
                SET status = 'PROCESSING', locked_by = ?, lease_expires_at = ?, attempts = e.attempts + 1, last_attempt_at = ?,
                    last_error = CASE WHEN picked.prev = 'PROCESSING' THEN 'LEASE_EXPIRED' ELSE e.last_error END
                FROM picked
                WHERE e.id = picked.id
                RETURNING e.id, e.event_type, e.aggregate_type, e.aggregate_id, e.payload::text AS payload, e.schema_version, e.attempts,
                          e.correlation_id, e.created_at, e.locked_by, (picked.prev = 'PROCESSING') AS recovered
                """, (rs, i) -> new Claimed(new OutboxEvent(rs.getObject("id", UUID.class), rs.getString("event_type"), rs.getString("aggregate_type"),
                        rs.getString("aggregate_id"), rs.getString("payload"), rs.getInt("schema_version"), rs.getInt("attempts"), rs.getString("correlation_id"),
                        rs.getTimestamp("created_at").toInstant(), rs.getString("locked_by")), rs.getBoolean("recovered")),
                ts(now), ts(now), limit, worker, ts(now.plus(lease)), ts(now));
    }

    /** @return false when the lease was lost (another worker owns the event now). */
    public boolean complete(OutboxEvent e, Instant now) {
        return jdbc.update("UPDATE outbox_events SET status = 'COMPLETED', processed_at = ?, lease_expires_at = NULL, locked_by = NULL, last_error = NULL, last_error_detail = NULL "
                + "WHERE id = ? AND status = 'PROCESSING' AND attempts = ?", ts(now), e.id(), e.attempts()) == 1;
    }

    public boolean retryLater(OutboxEvent e, Instant availableAt, String errorClass, String detail) {
        return jdbc.update("UPDATE outbox_events SET status = 'RETRY', available_at = ?, lease_expires_at = NULL, locked_by = NULL, last_error = ?, last_error_detail = ? "
                + "WHERE id = ? AND status = 'PROCESSING' AND attempts = ?", ts(availableAt), errorClass, trim(detail), e.id(), e.attempts()) == 1;
    }

    public boolean deadLetter(OutboxEvent e, String errorClass, String detail) {
        return jdbc.update("UPDATE outbox_events SET status = 'DEAD_LETTER', lease_expires_at = NULL, locked_by = NULL, last_error = ?, last_error_detail = ? "
                + "WHERE id = ? AND status = 'PROCESSING' AND attempts = ?", errorClass, trim(detail), e.id(), e.attempts()) == 1;
    }

    /** Puts a dead-lettered event back in the queue with a fresh attempt budget. Only DEAD_LETTER rows are eligible. */
    public boolean replay(UUID id, Instant now) {
        return jdbc.update("UPDATE outbox_events SET status = 'PENDING', attempts = 0, available_at = ?, last_error = NULL, last_error_detail = NULL "
                + "WHERE id = ? AND status = 'DEAD_LETTER'", ts(now), id) == 1;
    }

    public int deleteCompletedBefore(Instant cutoff, int limit) {
        return jdbc.update("DELETE FROM outbox_events WHERE id IN (SELECT id FROM outbox_events WHERE status = 'COMPLETED' AND processed_at < ? LIMIT ?)", ts(cutoff), limit);
    }

    public Map<OutboxStatus, Long> countsByStatus() {
        Map<OutboxStatus, Long> out = new java.util.EnumMap<>(OutboxStatus.class);
        for (OutboxStatus s : OutboxStatus.values()) out.put(s, 0L);
        jdbc.query("SELECT status, count(*) FROM outbox_events GROUP BY status", rs -> {
            out.put(OutboxStatus.valueOf(rs.getString(1)), rs.getLong(2));
        });
        return out;
    }

    /** Age of the oldest event that is due but not finished (PENDING/RETRY past available_at, or PROCESSING past its lease). Empty = nothing waiting. */
    public Optional<Instant> oldestWaiting(Instant now) {
        Timestamp t = jdbc.queryForObject("SELECT min(CASE WHEN status = 'PROCESSING' THEN lease_expires_at ELSE available_at END) FROM outbox_events "
                + "WHERE (status IN ('PENDING', 'RETRY') AND available_at <= ?) OR (status = 'PROCESSING' AND lease_expires_at <= ?)", Timestamp.class, ts(now), ts(now));
        return Optional.ofNullable(t).map(Timestamp::toInstant);
    }

    public Optional<Row> find(UUID id) {
        return jdbc.query(SELECT + " WHERE id = ?", ROW, id).stream().findFirst();
    }

    public List<Row> list(String status, String type, int limit, int offset) {
        return jdbc.query(SELECT + " WHERE (?::text IS NULL OR status = ?) AND (?::text IS NULL OR event_type = ?) ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
                ROW, status, status, type, type, limit, offset);
    }

    public long count(String status, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE (?::text IS NULL OR status = ?) AND (?::text IS NULL OR event_type = ?)", Long.class, status, status, type, type);
    }

    private static final String SELECT = "SELECT id, event_type, aggregate_type, aggregate_id, schema_version, status, attempts, available_at, last_attempt_at, last_error, "
            + "last_error_detail, processed_at, correlation_id, created_at FROM outbox_events";

    private static final RowMapper<Row> ROW = (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("event_type"), rs.getString("aggregate_type"),
            rs.getString("aggregate_id"), rs.getInt("schema_version"), OutboxStatus.valueOf(rs.getString("status")), rs.getInt("attempts"),
            rs.getTimestamp("available_at").toInstant(), instant(rs.getTimestamp("last_attempt_at")), rs.getString("last_error"), rs.getString("last_error_detail"),
            instant(rs.getTimestamp("processed_at")), rs.getString("correlation_id"), rs.getTimestamp("created_at").toInstant());

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static String trim(String s) {
        return s == null ? null : (s.length() > 300 ? s.substring(0, 300) : s);
    }
}
