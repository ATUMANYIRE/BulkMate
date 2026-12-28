package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

class MfaIT extends FlowSupport {
    @Autowired MfaService mfa;
    @Autowired MeterRegistry metrics;

    private String codeFor(UUID user, long stepOffset) {
        byte[] secret = mfa.decrypt(user, jdbc.queryForObject("SELECT secret_enc FROM user_mfa WHERE user_id = ?", String.class, user));
        return Totp.code(secret, Totp.stepAt(clock.instant().getEpochSecond()) + stepOffset);
    }

    private Res login(TestUser u, String code) {
        Map<String, Object> body = code == null ? Map.of("email", u.email, "password", TestApi.PASSWORD) : Map.of("email", u.email, "password", TestApi.PASSWORD, "mfaCode", code);
        return api.call(HttpMethod.POST, "/api/v1/auth/login", null, body, Map.of());
    }

    private String tokenBeforeConfirm;

    private TestUser enrolled() {
        TestUser u = api.registerVerified("mfa");
        tokenBeforeConfirm = u.token();
        Res e = api.post(u, "/api/v1/auth/mfa/enroll", null);
        assertThat(e.status()).as(e.raw()).isEqualTo(200);
        assertThat(e.str("otpauthUri")).startsWith("otpauth://totp/").contains("secret=" + e.str("secret"));
        clock.advance(Duration.ofSeconds(2));       // token timestamps have one-second resolution: make "before" strictly before
        assertThat(api.callWithToken(HttpMethod.POST, "/api/v1/auth/mfa/confirm", tokenBeforeConfirm, Map.of("code", codeFor(u.id, 0)), Map.of()).status()).isEqualTo(204);
        return u;
    }

    @Test
    void enrolmentProtectsNothingUntilConfirmed_andTheSecretIsEncryptedAtRest() {
        TestUser u = api.registerVerified("mfa");
        Res e = api.post(u, "/api/v1/auth/mfa/enroll", null);
        assertThat(jdbc.queryForObject("SELECT secret_enc FROM user_mfa WHERE user_id = ?", String.class, u.id)).doesNotContain(e.str("secret"));
        assertThat(login(u, null).status()).as("unconfirmed: password alone still works").isEqualTo(200);
        Res wrong = api.post(u, "/api/v1/auth/mfa/confirm", Map.of("code", "000000"));
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(api.post(u, "/api/v1/auth/mfa/confirm", Map.of("code", "12ab")).status()).as("shape is validated").isEqualTo(400);
        assertThat(api.get(u, "/api/v1/auth/mfa").json().path("enrolled").asBoolean()).isFalse();
    }

    @Test
    void onceConfirmedLoginNeedsAFreshCode_andACodeWorksOnlyOnce() {
        TestUser u = enrolled();
        assertThat(api.callWithToken(HttpMethod.GET, "/api/v1/auth/mfa", tokenBeforeConfirm, null, Map.of()).status()).as("sessions from before the factor existed were ended").isEqualTo(401);

        Res none = login(u, null);
        assertThat(none.status()).isEqualTo(401);
        assertThat(none.str("code")).isEqualTo("MFA_REQUIRED");
        Res bad = login(u, "123456");
        assertThat(bad.status()).isEqualTo(401);
        assertThat(bad.str("code")).isEqualTo("MFA_INVALID");

        clock.advance(Duration.ofSeconds(31));
        String code = codeFor(u.id, 0);
        Res ok = login(u, code);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        assertThat(login(u, code).status()).as("the same code cannot be replayed").isEqualTo(401);
        clock.advance(Duration.ofSeconds(31));
        assertThat(login(u, codeFor(u.id, 0)).status()).isEqualTo(200);
        assertThat(metrics.counter("bulkmate.security.events", "type", "MFA_FAILED").count()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void repeatedWrongCodesLockTheFactorForAWhile() {
        TestUser u = enrolled();
        clock.advance(Duration.ofSeconds(31));
        for (int i = 0; i < 5; i++) assertThat(login(u, "000000").status()).isEqualTo(401);
        assertThat(login(u, codeFor(u.id, 0)).status()).as("locked: even the right code is refused").isEqualTo(401);
        clock.advance(Duration.ofMinutes(6));
        assertThat(login(u, codeFor(u.id, 0)).status()).isEqualTo(200);
    }

    @Test
    void onlyASuperAdministratorCanResetAFactor_andTheUserMustThenEnrolAgain() {
        TestUser u = enrolled(), admin = admin(), sup = superAdmin();
        assertThat(api.delete(admin, "/api/v1/admin/users/" + u.id + "/mfa").status()).isEqualTo(403);
        assertThat(api.delete(sup, "/api/v1/admin/users/" + u.id + "/mfa").status()).isEqualTo(204);
        assertThat(login(u, null).status()).as("back to password only").isEqualTo(200);
        assertThat(count("SELECT count(*) FROM audit_logs WHERE action = 'MFA_RESET' AND entity_id = ?", u.id.toString())).isEqualTo(1);
        assertThat(api.delete(sup, "/api/v1/admin/users/" + UUID.randomUUID() + "/mfa").status()).isEqualTo(404);
    }

    @Test
    void failedLoginsAreCountedAsSecurityEvents() {
        TestUser u = api.registerVerified("mfa");
        double before = metrics.counter("bulkmate.security.events", "type", "LOGIN_FAILED").count();
        api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", "Wrong-password-1"), Map.of());
        assertThat(metrics.counter("bulkmate.security.events", "type", "LOGIN_FAILED").count()).isEqualTo(before + 1);
        assertThat(count("SELECT count(*) FROM audit_logs WHERE action = 'LOGIN_FAILED' AND entity_id = ?", u.id.toString())).isEqualTo(1);
    }
}
