package com.bulkmate.identity;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.mail.EmailSender;
import com.bulkmate.identity.AuthDtos.*;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {
    private static final String INVALID = "Invalid email or password";

    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final UserTokenRepository userTokens;
    private final PasswordEncoder encoder;
    private final JwtTokenService jwt;
    private final EmailSender email;
    private final AuditService audit;
    private final MfaService mfa;
    private final SecurityEvents events;
    private final LoginAnomalyDetector anomalies;
    private final BulkMateProperties props;
    private final Clock clock;
    /** Constant-time decoy so unknown e-mails cost the same as wrong passwords. */
    private volatile String decoyHash;

    @Transactional
    public TokenResponse register(RegisterRequest r, String userAgent, String ip) {
        String mail = r.email().trim().toLowerCase();
        if (users.findByEmail(mail).isPresent()) throw ApiException.conflict("EMAIL_TAKEN", "An account with this e-mail already exists");
        User u = new User();
        u.setEmail(mail);
        u.setPasswordHash(encoder.encode(r.password()));
        u.setDisplayName(r.displayName().trim());
        u.setPhone(r.phone());
        u.setCountryCode(r.countryCode() == null ? null : r.countryCode().toUpperCase());
        u.getRoles().add(Role.CUSTOMER);
        try {
            users.saveAndFlush(u);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("EMAIL_TAKEN", "An account with this e-mail already exists");
        }
        sendVerification(u);
        audit.record(u.getId(), "USER_REGISTERED", "User", u.getId(), Map.of());
        return issue(u, UUID.randomUUID(), userAgent, ip, false);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse login(LoginRequest r, String userAgent, String ip) {
        Instant now = Instant.now(clock);
        User u = users.findByEmail(r.email().trim()).orElse(null);
        if (u == null) {
            encoder.matches(r.password(), decoy());
            sprayCheck(ip, r.email());
            throw ApiException.unauthorized(INVALID);
        }
        if (u.getLockedUntil() != null && u.getLockedUntil().isAfter(now)) {
            encoder.matches(r.password(), decoy());
            events.record("LOGIN_BLOCKED_LOCKED", u.getId(), ip, Map.of());
            sprayCheck(ip, r.email());
            throw ApiException.unauthorized(INVALID);
        }
        if (!encoder.matches(r.password(), u.getPasswordHash())) {
            u.setFailedLoginAttempts(u.getFailedLoginAttempts() + 1);
            if (u.getFailedLoginAttempts() >= props.security().maxFailedLogins()) {
                u.setLockedUntil(now.plus(props.security().lockDuration()));
                u.setFailedLoginAttempts(0);
                events.record("ACCOUNT_LOCKED", u.getId(), ip, Map.of());
            }
            events.record("LOGIN_FAILED", u.getId(), ip, Map.of());
            sprayCheck(ip, r.email());
            throw ApiException.unauthorized(INVALID);
        }
        if (u.getStatus() != UserStatus.ACTIVE) throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_DISABLED", "This account is not active");
        boolean secondFactor = false;
        if (mfa.enrolled(u.getId())) {              // the password was right; a confirmed second factor is now mandatory
            if (r.mfaCode() == null || r.mfaCode().isBlank()) throw new ApiException(HttpStatus.UNAUTHORIZED, "MFA_REQUIRED", "A verification code is required");
            mfa.verifyLogin(u.getId(), r.mfaCode().trim(), ip);
            secondFactor = true;
        }
        if (refreshTokens.countByUserId(u.getId()) > 0 && refreshTokens.countByUserIdAndIpAddress(u.getId(), ip) == 0) {
            events.record("LOGIN_NEW_IP", u.getId(), ip, Map.of("privileged", u.isAdmin()));     // a signal, not a block
        }
        u.setFailedLoginAttempts(0);
        u.setLockedUntil(null);
        u.setLastLoginAt(now);
        audit.record(u.getId(), "LOGIN_SUCCEEDED", "User", u.getId(), Map.of("mfa", secondFactor));
        return issue(u, UUID.randomUUID(), userAgent, ip, secondFactor);
    }

    /** Rotation: each refresh token is single-use. Presenting a used one revokes the whole family (theft signal). */
    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse refresh(String raw, String userAgent, String ip) {
        Instant now = Instant.now(clock);
        RefreshToken t = refreshTokens.lockByHash(TokenCodec.sha256(raw)).orElseThrow(() -> ApiException.unauthorized("Invalid refresh token"));
        if (t.getRevokedAt() != null) {
            refreshTokens.revokeFamily(t.getFamilyId(), now);
            events.record("REFRESH_TOKEN_REUSE_DETECTED", t.getUserId(), ip, Map.of("familyId", t.getFamilyId().toString()));
            throw ApiException.unauthorized("Invalid refresh token");
        }
        if (!t.getExpiresAt().isAfter(now)) throw ApiException.unauthorized("Refresh token expired");
        User u = users.findById(t.getUserId()).orElseThrow(() -> ApiException.unauthorized("Invalid refresh token"));
        if (u.getStatus() != UserStatus.ACTIVE) throw ApiException.unauthorized("Invalid refresh token");
        TokenResponse next = issue(u, t.getFamilyId(), userAgent, ip, t.isMfaVerified());
        t.setRevokedAt(now);
        return next;
    }

    @Transactional
    public void logout(String raw) {
        refreshTokens.lockByHash(TokenCodec.sha256(raw)).ifPresent(t -> refreshTokens.revokeFamily(t.getFamilyId(), Instant.now(clock)));
    }

    @Transactional
    public void logoutAll(UUID userId) {
        Instant now = Instant.now(clock);
        refreshTokens.revokeAllForUser(userId, now);
        users.findById(userId).ifPresent(u -> u.setTokensValidAfter(now));
    }

    @Transactional
    public void forgotPassword(String emailAddress) {
        users.findByEmail(emailAddress.trim()).ifPresent(u -> {
            String raw = newToken(u, UserToken.Purpose.PASSWORD_RESET, props.security().resetTokenTtl());
            email.send(u.getEmail(), "Reset your BulkMate password",
                    "Use this link to reset your password (valid " + props.security().resetTokenTtl().toMinutes() + " minutes):\n"
                            + props.publicBaseUrl() + "/reset-password?token=" + raw + "\nIf you did not request this, ignore this e-mail.");
            audit.record(u.getId(), "PASSWORD_RESET_REQUESTED", "User", u.getId(), Map.of());
        });
        // Always succeeds silently so the endpoint cannot be used to discover registered e-mails.
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void resetPassword(ResetPasswordRequest r) {
        UserToken t = consume(r.token(), UserToken.Purpose.PASSWORD_RESET);
        User u = users.findById(t.getUserId()).orElseThrow(() -> ApiException.badRequest("INVALID_TOKEN", "Invalid or expired token"));
        Instant now = Instant.now(clock);
        u.setPasswordHash(encoder.encode(r.newPassword()));
        u.setTokensValidAfter(now);
        u.setFailedLoginAttempts(0);
        u.setLockedUntil(null);
        refreshTokens.revokeAllForUser(u.getId(), now);
        audit.record(u.getId(), "PASSWORD_RESET_COMPLETED", "User", u.getId(), Map.of());
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void changePassword(UUID userId, ChangePasswordRequest r) {
        User u = users.findById(userId).orElseThrow(() -> ApiException.notFound("User"));
        if (!encoder.matches(r.currentPassword(), u.getPasswordHash())) throw ApiException.unprocessable("WRONG_PASSWORD", "Current password is incorrect");
        Instant now = Instant.now(clock);
        u.setPasswordHash(encoder.encode(r.newPassword()));
        u.setTokensValidAfter(now);
        refreshTokens.revokeAllForUser(u.getId(), now);
        audit.record(u.getId(), "PASSWORD_CHANGED", "User", u.getId(), Map.of());
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void verifyEmail(String token) {
        UserToken t = consume(token, UserToken.Purpose.EMAIL_VERIFICATION);
        users.findById(t.getUserId()).ifPresent(u -> u.setEmailVerified(true));
    }

    @Transactional
    public void resendVerification(UUID userId) {
        User u = users.findById(userId).orElseThrow(() -> ApiException.notFound("User"));
        if (!u.isEmailVerified()) sendVerification(u);
    }

    private void sendVerification(User u) {
        String raw = newToken(u, UserToken.Purpose.EMAIL_VERIFICATION, props.security().verificationTokenTtl());
        email.send(u.getEmail(), "Verify your BulkMate e-mail",
                "Welcome to BulkMate! Confirm your e-mail address:\n" + props.publicBaseUrl() + "/verify-email?token=" + raw);
    }

    private String newToken(User u, UserToken.Purpose purpose, java.time.Duration ttl) {
        Instant now = Instant.now(clock);
        userTokens.invalidateOutstanding(u.getId(), purpose, now);
        String raw = TokenCodec.random();
        UserToken t = new UserToken();
        t.setUserId(u.getId());
        t.setPurpose(purpose);
        t.setTokenHash(TokenCodec.sha256(raw));
        t.setExpiresAt(now.plus(ttl));
        userTokens.save(t);
        return raw;
    }

    private UserToken consume(String raw, UserToken.Purpose purpose) {
        UserToken t = userTokens.findByTokenHashAndPurpose(TokenCodec.sha256(raw), purpose)
                .orElseThrow(() -> ApiException.badRequest("INVALID_TOKEN", "Invalid or expired token"));
        Instant now = Instant.now(clock);
        if (t.getUsedAt() != null || !t.getExpiresAt().isAfter(now)) throw ApiException.badRequest("INVALID_TOKEN", "Invalid or expired token");
        t.setUsedAt(now);
        return t;
    }

    private void sprayCheck(String ip, String identifier) {
        if (anomalies.failure(ip, identifier)) events.record("LOGIN_IP_SPRAY", null, ip, Map.of());
    }

    private TokenResponse issue(User u, UUID family, String userAgent, String ip, boolean mfaVerified) {
        String raw = TokenCodec.random();
        RefreshToken rt = new RefreshToken();
        rt.setUserId(u.getId());
        rt.setFamilyId(family);
        rt.setTokenHash(TokenCodec.sha256(raw));
        rt.setExpiresAt(Instant.now(clock).plus(props.security().refreshTtl()));
        rt.setUserAgent(userAgent == null ? null : userAgent.substring(0, Math.min(200, userAgent.length())));
        rt.setIpAddress(ip);
        rt.setMfaVerified(mfaVerified);
        refreshTokens.save(rt);
        return new TokenResponse(jwt.issueAccessToken(u, mfaVerified), "Bearer", jwt.accessTtlSeconds(u), raw, UserDto.of(u));
    }

    private String decoy() {
        if (decoyHash == null) decoyHash = encoder.encode("decoy-password-for-timing-equalisation");
        return decoyHash;
    }
}
