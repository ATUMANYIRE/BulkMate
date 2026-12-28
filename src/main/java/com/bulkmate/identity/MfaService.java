package com.bulkmate.identity;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.config.BulkMateProperties;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * TOTP second factor. Secrets are encrypted at rest (AES-256-GCM, authenticated with the user id), a code can be used once, and repeated
 * wrong codes lock the factor for a while. Enrolment is unconfirmed (and protects nothing) until the user proves they can produce a code.
 */
@Service
@RequiredArgsConstructor
public class MfaService {
    private static final int MAX_FAILURES = 5;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final BulkMateProperties props;
    private final SecurityEvents events;
    private final Clock clock;

    public record Enrollment(String secret, String otpauthUri) {}

    private record Row(String secretEnc, boolean confirmed, long lastStep, int failed, Instant lockedUntil) {}

    public boolean configured() {
        return props.security().mfaEncryptionKey().length() >= 32;
    }

    private void requireConfigured() {
        if (!configured()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "MFA_NOT_CONFIGURED", "Multi-factor authentication is not configured on this server");
    }

    private Row row(UUID userId) {
        return jdbc.query("SELECT secret_enc, confirmed_at, last_step, failed_attempts, locked_until FROM user_mfa WHERE user_id = ?",
                (rs, i) -> new Row(rs.getString(1), rs.getTimestamp(2) != null, rs.getLong(3), rs.getInt(4), rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()), userId)
                .stream().findFirst().orElse(null);
    }

    /** True when a confirmed second factor protects this account (login must then present a code). */
    @Transactional(readOnly = true)
    public boolean enrolled(UUID userId) {
        Row r = row(userId);
        return r != null && r.confirmed();
    }

    /** Starts (or restarts, while unconfirmed) enrolment. The secret is shown exactly once, here. */
    @Transactional
    public Enrollment enroll(UUID userId, String accountName) {
        requireConfigured();
        Row existing = row(userId);
        if (existing != null && existing.confirmed()) throw ApiException.conflict("MFA_ALREADY_ENROLLED", "A second factor is already active; ask a super administrator to reset it");
        byte[] secret = Totp.newSecret();
        jdbc.update("INSERT INTO user_mfa (user_id, secret_enc) VALUES (?, ?) ON CONFLICT (user_id) DO UPDATE SET secret_enc = EXCLUDED.secret_enc, failed_attempts = 0, locked_until = NULL, last_step = 0",
                userId, encrypt(userId, secret));
        String b32 = Totp.base32(secret);
        String issuer = java.net.URLEncoder.encode(props.security().mfaIssuer(), StandardCharsets.UTF_8).replace("+", "%20");
        String label = java.net.URLEncoder.encode(accountName, StandardCharsets.UTF_8).replace("+", "%20");
        events.record("MFA_ENROLLMENT_STARTED", userId, null, Map.of());
        return new Enrollment(b32, "otpauth://totp/" + issuer + ":" + label + "?secret=" + b32 + "&issuer=" + issuer + "&algorithm=SHA1&digits=6&period=30");
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void confirm(UUID userId, String code) {
        requireConfigured();
        Row r = row(userId);
        if (r == null) throw ApiException.conflict("MFA_NOT_STARTED", "Start enrolment first");
        if (r.confirmed()) throw ApiException.conflict("MFA_ALREADY_ENROLLED", "Already confirmed");
        check(userId, r, code);
        jdbc.update("UPDATE user_mfa SET confirmed_at = ? WHERE user_id = ?", Timestamp.from(Instant.now(clock)), userId);
        events.record("MFA_ENROLLED", userId, null, Map.of());
    }

    /** Verifies a login code. Throws 401 {@code MFA_INVALID} on any failure; the reason is not distinguished to the caller. */
    @Transactional(noRollbackFor = ApiException.class)
    public void verifyLogin(UUID userId, String code, String ip) {
        Row r = row(userId);
        if (r == null || !r.confirmed()) return;
        try {
            check(userId, r, code);
        } catch (ApiException e) {
            events.record("MFA_FAILED", userId, ip, Map.of());
            throw e;
        }
    }

    private void check(UUID userId, Row r, String code) {
        Instant now = Instant.now(clock);
        if (r.lockedUntil() != null && r.lockedUntil().isAfter(now)) throw new ApiException(HttpStatus.UNAUTHORIZED, "MFA_INVALID", "Invalid verification code");
        long step = Totp.match(decrypt(userId, r.secretEnc()), code, Totp.stepAt(now.getEpochSecond()));
        // a step is accepted at most once: the conditional update is also what makes two simultaneous submissions of the same code safe
        boolean ok = step > 0 && jdbc.update("UPDATE user_mfa SET last_step = ?, failed_attempts = 0, locked_until = NULL WHERE user_id = ? AND last_step < ?", step, userId, step) == 1;
        if (ok) return;
        int failed = r.failed() + 1;
        Timestamp lock = failed >= MAX_FAILURES ? Timestamp.from(now.plusSeconds(300)) : null;
        jdbc.update("UPDATE user_mfa SET failed_attempts = ?, locked_until = ? WHERE user_id = ?", failed >= MAX_FAILURES ? 0 : failed, lock, userId);
        if (lock != null) events.record("MFA_LOCKED", userId, null, Map.of());
        throw new ApiException(HttpStatus.UNAUTHORIZED, "MFA_INVALID", "Invalid verification code");
    }

    /** Super-administrator recovery for a lost device. The user's sessions are revoked by the caller. */
    @Transactional
    public boolean reset(UUID actor, UUID userId) {
        boolean had = jdbc.update("DELETE FROM user_mfa WHERE user_id = ?", userId) == 1;
        if (had) events.record("MFA_RESET", userId, null, Map.of("by", actor.toString()));
        return had;
    }

    // ---- encryption at rest -------------------------------------------------------------------------------------------

    private SecretKeySpec key() {
        try {
            return new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(props.security().mfaEncryptionKey().getBytes(StandardCharsets.UTF_8)), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] aad(UUID userId) {
        return ByteBuffer.allocate(16).putLong(userId.getMostSignificantBits()).putLong(userId.getLeastSignificantBits()).array();
    }

    String encrypt(UUID userId, byte[] plain) {
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            c.updateAAD(aad(userId));
            byte[] ct = c.doFinal(plain);
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    byte[] decrypt(UUID userId, String stored) {
        try {
            byte[] all = Base64.getDecoder().decode(stored);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
            c.updateAAD(aad(userId));
            return c.doFinal(all, 12, all.length - 12);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("MFA secret could not be decrypted (wrong key?)", e);
        }
    }
}
