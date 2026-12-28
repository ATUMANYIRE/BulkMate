package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;

/** With require-admin-mfa on, a password-only admin session is useless for admin APIs; a session that passed a second factor is not. */
@TestPropertySource(properties = {"bulkmate.security.require-admin-mfa=true", "bulkmate.security.admin-access-ttl=5m"})
class AdminMfaEnforcementIT extends FlowSupport {
    @Autowired MfaService mfa;

    private Res login(TestUser u, String code) {
        Map<String, Object> body = code == null ? Map.of("email", u.email, "password", TestApi.PASSWORD) : Map.of("email", u.email, "password", TestApi.PASSWORD, "mfaCode", code);
        return api.call(HttpMethod.POST, "/api/v1/auth/login", null, body, Map.of());
    }

    @Test
    void adminApisNeedASecondFactorSession_enrolmentStaysReachable_customersAreUnaffected() {
        TestUser admin = admin();
        TestUser customer = api.registerVerified("customer");
        assertThat(api.get(admin, "/api/v1/admin/users").status()).as("password-only admin session").isEqualTo(403);
        assertThat(api.get(customer, "/api/v1/groups").status()).isEqualTo(200);
        assertThat(api.get(customer, "/api/v1/admin/users").status()).isEqualTo(403);

        assertThat(api.post(admin, "/api/v1/auth/mfa/enroll", null).status()).as("an admin without MFA can still enrol").isEqualTo(200);
        byte[] secret = mfa.decrypt(admin.id, jdbc.queryForObject("SELECT secret_enc FROM user_mfa WHERE user_id = ?", String.class, admin.id));
        assertThat(api.post(admin, "/api/v1/auth/mfa/confirm", Map.of("code", Totp.code(secret, Totp.stepAt(clock.instant().getEpochSecond())))).status()).isEqualTo(204);

        clock.advance(Duration.ofSeconds(31));
        Res session = login(admin, Totp.code(secret, Totp.stepAt(clock.instant().getEpochSecond())));
        assertThat(session.status()).as(session.raw()).isEqualTo(200);
        assertThat(session.json().path("expiresIn").asLong()).as("admin tokens are shorter than the 15 minute default").isEqualTo(300);
        String token = session.str("accessToken");
        assertThat(api.callWithToken(HttpMethod.GET, "/api/v1/admin/users", token, null, Map.of()).status()).isEqualTo(200);

        Res refreshed = api.call(HttpMethod.POST, "/api/v1/auth/refresh", null, Map.of("refreshToken", session.str("refreshToken")), Map.of());
        assertThat(refreshed.status()).isEqualTo(200);
        assertThat(api.callWithToken(HttpMethod.GET, "/api/v1/admin/users", refreshed.str("accessToken"), null, Map.of()).status()).as("a refreshed session keeps the factor").isEqualTo(200);
        assertThat(customer.token()).isNotBlank();
    }
}
