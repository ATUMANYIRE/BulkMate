package com.bulkmate.common.idempotency;

import com.bulkmate.common.api.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Replays the stored response for a repeated (user, endpoint, Idempotency-Key). The marker row is inserted in the SAME
 * transaction as the business change: a concurrent duplicate blocks on the unique index until the first request
 * commits, then replays its response. If the action fails, the marker rolls back so the client may retry.
 */
@Service
@RequiredArgsConstructor
public class IdempotencyService {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{8,100}");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    @Transactional(propagation = Propagation.MANDATORY)
    public <R> R execute(UUID userId, String key, String endpoint, Object request, Class<R> type, Supplier<R> action) {
        if (key == null || key.isBlank()) return action.get();
        if (!KEY.matcher(key).matches()) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 8-100 chars of [A-Za-z0-9_.:-]");
        }
        String hash = hash(request);
        int inserted = jdbc.update("INSERT INTO idempotency_records (id, user_id, idem_key, endpoint, request_hash) "
                + "VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", UUID.randomUUID(), userId, key, endpoint, hash);
        if (inserted == 0) {
            List<String[]> rows = jdbc.query("SELECT request_hash, response_body FROM idempotency_records "
                            + "WHERE user_id = ? AND endpoint = ? AND idem_key = ?",
                    (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, userId, endpoint, key);
            if (rows.isEmpty() || rows.get(0)[1] == null) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS", "A request with this Idempotency-Key is still being processed");
            }
            if (!rows.get(0)[0].trim().equals(hash)) {
                throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED", "This Idempotency-Key was already used with a different request");
            }
            try {
                return mapper.readValue(rows.get(0)[1], type);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Corrupt idempotency record", e);
            }
        }
        R result = action.get();
        try {
            jdbc.update("UPDATE idempotency_records SET response_status = 200, response_body = ? "
                    + "WHERE user_id = ? AND endpoint = ? AND idem_key = ?", mapper.writeValueAsString(result), userId, endpoint, key);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }

    private String hash(Object request) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsString(request).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
