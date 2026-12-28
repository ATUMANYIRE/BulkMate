package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.config.BulkMateProperties.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class StartupGuardsTest {
    private static final String KEY = "prod-mfa-key-0123456789-abcdefghijklmnopqrstuv";

    private BulkMateProperties props(boolean simulated, boolean mfa, String mfaKey, Map<String, ProviderSettings> providers) {
        return new BulkMateProperties("https://app.example",
                new Security("a-real-production-secret-0123456789-abcdef", "bulkmate", Duration.ofMinutes(15), Duration.ofDays(30), Duration.ofHours(1), Duration.ofHours(48), true, 5,
                        Duration.ofMinutes(15), 12, List.of("https://app.example"), 1_048_576, mfa, mfaKey, "BulkMate", Duration.ofMinutes(10)),
                new Fetch("Bot", Duration.ofSeconds(2), Duration.ofSeconds(8), Duration.ofSeconds(15), 2_097_152, 4, List.of(80, 443), List.of(), true, Duration.ofHours(1), Duration.ofHours(24)),
                new RateLimit(true, 20, 300, 10, 600),
                new Payments("MTN_MOMO", simulated, "", Duration.ofSeconds(10), 2, "https://api.example", new Recovery("ALL_OR_REFUND", Duration.ZERO, Duration.ofHours(6), 2, Duration.ofHours(24)), providers),
                new Pricing(List.of("RWF")), new Procurement(false), new Scheduling(true), new Dev(false, false), new Bootstrap("", ""), new Ecommerce(Map.of()),
                new Outbox(true, Duration.ofSeconds(1), 20, 4, Duration.ofMinutes(2), Duration.ofSeconds(60), Duration.ofSeconds(20), Duration.ofDays(14), Duration.ofSeconds(30),
                        new Policy(8, Duration.ofSeconds(5), Duration.ofMinutes(15), 0.2), Map.of()),
                new Market("RW", "RWF", "Africa/Kigali", "250", 9, List.of("7"), List.of("MTN_MOMO", "AIRTEL_MONEY"), Map.of()));
    }

    private StartupGuards guards(String profile, BulkMateProperties p) {
        var env = new MockEnvironment();
        env.setActiveProfiles(profile);
        return new StartupGuards(env, p);
    }

    @Test
    void aSoundProductionConfigurationBoots() {
        assertThatCode(() -> guards("prod", props(false, true, KEY, Map.of())).check()).doesNotThrowAnyException();
    }

    @Test
    void productionRefusesSimulatedPaymentsAndMissingMfaConfiguration() {
        assertThatThrownBy(() -> guards("prod", props(true, true, KEY, Map.of())).check()).hasMessageContaining("simulated-enabled");
        assertThatThrownBy(() -> guards("prod", props(false, false, KEY, Map.of())).check()).hasMessageContaining("require-admin-mfa");
        assertThatThrownBy(() -> guards("prod", props(false, true, "short", Map.of())).check()).hasMessageContaining("MFA_ENCRYPTION_KEY");
        assertThatThrownBy(() -> guards("prod", props(false, true, "dev-only-mfa-key-0123456789-abcdefghijklmnop", Map.of())).check()).hasMessageContaining("MFA_ENCRYPTION_KEY");
    }

    @Test
    void anEnabledProviderNeedsProductionHttpsAndCredentials() {
        var ok = new ProviderSettings(true, "production", "https://p.example", "https://api.example/cb", Map.of("k", "v"));
        assertThatCode(() -> guards("prod", props(false, true, KEY, Map.of("MTN_MOMO", ok))).check()).doesNotThrowAnyException();
        assertThatThrownBy(() -> guards("prod", props(false, true, KEY, Map.of("MTN_MOMO", new ProviderSettings(true, "sandbox", "https://p.example", "https://api.example/cb", Map.of("k", "v"))))).check())
                .hasMessageContaining("non-production");
        assertThatThrownBy(() -> guards("prod", props(false, true, KEY, Map.of("MTN_MOMO", new ProviderSettings(true, "production", "http://p.example", "https://api.example/cb", Map.of("k", "v"))))).check())
                .hasMessageContaining("https");
        assertThatThrownBy(() -> guards("prod", props(false, true, KEY, Map.of("MTN_MOMO", new ProviderSettings(true, "production", "https://p.example", "https://api.example/cb", Map.of("k", ""))))).check())
                .hasMessageContaining("credentials");
        assertThatCode(() -> guards("prod", props(false, true, KEY, Map.of("MTN_MOMO", new ProviderSettings(false, "sandbox", "", "", Map.of())))).check()).as("a disabled provider is ignored").doesNotThrowAnyException();
    }

    @Test
    void otherProfilesAreNotChecked() {
        assertThatCode(() -> guards("dev", props(true, false, "", Map.of())).check()).doesNotThrowAnyException();
    }
}
