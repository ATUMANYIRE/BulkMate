package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.IntegrationTest;
import com.bulkmate.support.MutableClock;
import com.bulkmate.support.TestApi;
import com.bulkmate.support.TestApi.Res;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

class AuthIT extends IntegrationTest {
    @Autowired TestApi api;
    @Autowired MutableClock clock;

    @Test
    void registrationReturnsTokensAndNeverExposesSecrets() {
        var u = api.register("reg");
        Res me = api.get(u, "/api/v1/users/me");
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.str("email")).isEqualTo(u.email);
        assertThat(me.raw()).doesNotContain("password").doesNotContain("Hash").doesNotContain("refresh");
        assertThat(me.json().path("roles").toString()).contains("CUSTOMER");
        assertThat(me.json().path("emailVerified").asBoolean()).isFalse();
    }

    @Test
    void duplicateEmailAndWeakPasswordAreRejected() {
        var u = api.register("dup");
        Res dup = api.call(HttpMethod.POST, "/api/v1/auth/register", null,
                Map.of("email", u.email.toUpperCase(), "password", TestApi.PASSWORD, "displayName", "x"), Map.of());
        assertThat(dup.status()).isEqualTo(409);
        Res weak = api.call(HttpMethod.POST, "/api/v1/auth/register", null,
                Map.of("email", "weak@test.bulkmate.local", "password", "short1", "displayName", "x"), Map.of());
        assertThat(weak.status()).isEqualTo(400);
        assertThat(weak.str("code")).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void invalidCredentialsGetGenericError() {
        var u = api.register("login");
        Res bad = api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", "Wrong-password1"), Map.of());
        Res unknown = api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", "nobody@test.bulkmate.local", "password", "Wrong-password1"), Map.of());
        assertThat(bad.status()).isEqualTo(401);
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(bad.str("message")).isEqualTo(unknown.str("message"));
    }

    @Test
    void accountLocksAfterRepeatedFailuresThenRecovers() {
        var u = api.register("lock");
        for (int i = 0; i < 5; i++) api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", "Wrong-password1"), Map.of());
        Res locked = api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", TestApi.PASSWORD), Map.of());
        assertThat(locked.status()).isEqualTo(401);
        clock.advance(Duration.ofMinutes(16));
        Res ok = api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", TestApi.PASSWORD), Map.of());
        assertThat(ok.status()).isEqualTo(200);
    }

    @Test
    void protectedEndpointsRequireAValidToken() {
        assertThat(api.get("/api/v1/users/me").status()).isEqualTo(401);
        assertThat(api.callWithToken(HttpMethod.GET, "/api/v1/users/me", "garbage.token.value", null, Map.of()).status()).isEqualTo(401);
        assertThat(api.get("/api/v1/users/me").str("code")).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void accessTokenExpires() {
        var u = api.register("exp");
        String token = u.token();
        assertThat(api.callWithToken(HttpMethod.GET, "/api/v1/users/me", token, null, Map.of()).status()).isEqualTo(200);
        clock.advance(Duration.ofMinutes(16));
        assertThat(api.callWithToken(HttpMethod.GET, "/api/v1/users/me", token, null, Map.of()).status()).isEqualTo(401);
    }

    @Test
    void refreshTokensRotateAndReuseRevokesTheWholeFamily() {
        var u = api.register("rot");
        Res login = api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", TestApi.PASSWORD), Map.of());
        String r1 = login.str("refreshToken");
        Res second = api.call(HttpMethod.POST, "/api/v1/auth/refresh", null, Map.of("refreshToken", r1), Map.of());
        assertThat(second.status()).isEqualTo(200);
        String r2 = second.str("refreshToken");
        assertThat(r2).isNotEqualTo(r1);
        // replaying the old token is a theft signal: rejected AND the rotated token dies too
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/refresh", null, Map.of("refreshToken", r1), Map.of()).status()).isEqualTo(401);
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/refresh", null, Map.of("refreshToken", r2), Map.of()).status()).isEqualTo(401);
    }

    @Test
    void logoutRevokesRefreshToken() {
        var u = api.register("out");
        Res login = api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", TestApi.PASSWORD), Map.of());
        String r = login.str("refreshToken");
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/logout", null, Map.of("refreshToken", r), Map.of()).status()).isEqualTo(204);
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/refresh", null, Map.of("refreshToken", r), Map.of()).status()).isEqualTo(401);
    }

    @Test
    void passwordResetFlowInvalidatesOldSessionsAndTokenIsSingleUse() {
        var u = api.register("reset");
        String oldAccess = u.token();
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/password/forgot", null, Map.of("email", u.email), Map.of()).status()).isEqualTo(202);
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/password/forgot", null, Map.of("email", "ghost@test.bulkmate.local"), Map.of()).status()).isEqualTo(202);
        String token = api.latestToken(u.email, "reset-password");
        clock.advance(Duration.ofSeconds(2));
        Res reset = api.call(HttpMethod.POST, "/api/v1/auth/password/reset", null, Map.of("token", token, "newPassword", "Brand-new-pass-99"), Map.of());
        assertThat(reset.status()).isEqualTo(204);
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/password/reset", null, Map.of("token", token, "newPassword", "Another-pass-123"), Map.of()).status()).isEqualTo(400);
        assertThat(api.callWithToken(HttpMethod.GET, "/api/v1/users/me", oldAccess, null, Map.of()).status()).isEqualTo(401);
        assertThat(api.call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", u.email, "password", "Brand-new-pass-99"), Map.of()).status()).isEqualTo(200);
    }

    @Test
    void emailVerificationMarksAccountVerified() {
        var u = api.register("verify");
        api.verifyEmail(u.email);
        assertThat(api.get(u, "/api/v1/users/me").json().path("emailVerified").asBoolean()).isTrue();
    }

    @Test
    void customersCannotReachAdminEndpointsOrEscalateRoles() {
        var u = api.registerVerified("esc");
        assertThat(api.get(u, "/api/v1/admin/users").status()).isEqualTo(403);
        // roles in a self-service profile update are ignored
        api.patch(u, "/api/v1/users/me", Map.of("displayName", "Hacker", "roles", java.util.List.of("SUPER_ADMIN")));
        Res me = api.get(u, "/api/v1/users/me");
        assertThat(me.json().path("roles").toString()).doesNotContain("ADMIN");
        assertThat(api.get(u, "/api/v1/admin/users").status()).isEqualTo(403);
    }
}
