package com.bulkmate.common.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** All BulkMate configuration in one typed place. Secrets have no defaults (see application-dev.yml for dev-only values). */
@Validated
@ConfigurationProperties(prefix = "bulkmate")
public record BulkMateProperties(
        @DefaultValue("http://localhost:3000") String publicBaseUrl,
        @DefaultValue @Valid Security security,
        @DefaultValue Fetch fetch,
        @DefaultValue RateLimit rateLimit,
        @DefaultValue Payments payments,
        @DefaultValue Pricing pricing,
        @DefaultValue Procurement procurement,
        @DefaultValue Scheduling scheduling,
        @DefaultValue Dev dev,
        @DefaultValue Bootstrap bootstrap,
        @DefaultValue Ecommerce ecommerce,
        @DefaultValue Outbox outbox,
        @DefaultValue Market market) {

    public record Security(
            @NotBlank @Size(min = 32, message = "JWT secret must be at least 32 characters") String jwtSecret,
            @DefaultValue("bulkmate") String issuer,
            @DefaultValue("15m") Duration accessTtl,
            @DefaultValue("30d") Duration refreshTtl,
            @DefaultValue("1h") Duration resetTokenTtl,
            @DefaultValue("48h") Duration verificationTokenTtl,
            @DefaultValue("true") boolean requireEmailVerification,
            @DefaultValue("5") int maxFailedLogins,
            @DefaultValue("15m") Duration lockDuration,
            @DefaultValue("12") int bcryptStrength,
            @DefaultValue("http://localhost:3000") List<String> allowedOrigins,
            @DefaultValue("1048576") long maxRequestBytes,
            /** Privileged accounts (ADMIN, SUPER_ADMIN) must have TOTP enrolled before they can use admin APIs. */
            @DefaultValue("false") boolean requireAdminMfa,
            /** Key material for encrypting TOTP secrets at rest (AES-256-GCM). Required in prod when MFA is used. */
            @DefaultValue("") String mfaEncryptionKey,
            @DefaultValue("BulkMate") String mfaIssuer,
            /** Admin access tokens live shorter than customer tokens. */
            @DefaultValue("10m") Duration adminAccessTtl) {}

    public record Fetch(
            @DefaultValue("BulkMateBot/1.0") String userAgent,
            @DefaultValue("3s") Duration connectTimeout,
            @DefaultValue("8s") Duration readTimeout,
            @DefaultValue("15s") Duration totalTimeout,
            @DefaultValue("2097152") long maxBytes,
            @DefaultValue("4") int maxRedirects,
            @DefaultValue({"80", "443"}) List<Integer> allowedPorts,
            /** Hostnames/IPs that may resolve to private addresses (local test stores). Empty in production. */
            @DefaultValue List<String> trustedHosts,
            @DefaultValue("true") boolean respectRobots,
            @DefaultValue("1h") Duration robotsTtl,
            @DefaultValue("24h") Duration listingFreshness) {}

    public record RateLimit(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("20") int authPerMinute,
            @DefaultValue("300") int apiPerMinute,
            @DefaultValue("10") int submitPerMinute,
            @DefaultValue("600") int webhookPerMinute) {}

    public record Payments(
            @DefaultValue("SIMULATED") String defaultProvider,
            @DefaultValue("false") boolean simulatedEnabled,
            @DefaultValue("") String simulatedWebhookSecret,
            /** Request timeout applied to every outbound provider call. */
            @DefaultValue("10s") Duration requestTimeout,
            /** Provider-level retry budget inside one outbox attempt (the outbox adds its own, longer-lived retries). */
            @DefaultValue("2") int providerRetryLimit,
            /** Public base URL providers call back to; never contains a secret. */
            @DefaultValue("") String webhookBaseUrl,
            @DefaultValue Recovery recovery,
            /** Real providers keyed by code (e.g. MTN_MOMO). Absent or disabled means "not integrated". */
            @DefaultValue Map<String, ProviderSettings> providers) {}

    /** What happens when a group's payment deadline passes without everyone having paid. */
    public record Recovery(
            @DefaultValue("ALL_OR_REFUND") String policy,
            /** Extra time after the payment deadline before the policy is applied. Zero = apply at the deadline. */
            @DefaultValue("0s") Duration gracePeriod,
            /** WAIT_AND_RETRY: length of one extension and how many may be granted. Both are hard bounds. */
            @DefaultValue("6h") Duration extension,
            @DefaultValue("2") int maxExtensions,
            /** SHRINK_IF_REPRICED: how long participants have to accept a revised price. */
            @DefaultValue("24h") Duration consentWindow) {}

    /**
     * One real payment provider. Credential keys are defined by each adapter and documented with it; this record deliberately has no
     * provider-specific field names. {@link #toString()} never prints credentials.
     */
    public record ProviderSettings(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("SANDBOX") String environment,
            String baseUrl,
            String callbackUrl,
            @DefaultValue Map<String, String> credentials) {
        public boolean production() {
            return "PRODUCTION".equalsIgnoreCase(environment);
        }

        public boolean hasCredentials() {
            return credentials != null && !credentials.isEmpty() && credentials.values().stream().noneMatch(v -> v == null || v.isBlank());
        }

        @Override
        public String toString() {
            return "ProviderSettings[enabled=" + enabled + ", environment=" + environment + ", baseUrl=" + baseUrl + ", credentials=<"
                    + (credentials == null ? 0 : credentials.size()) + " redacted>]";
        }
    }

    /** Launch-market defaults. Domain logic reads these; nothing outside configuration hard-codes a country or currency. */
    public record Market(
            @DefaultValue("RW") String country,
            @DefaultValue("RWF") String currency,
            @DefaultValue("Africa/Kigali") String timezone,
            /** Calling code without '+'. */
            @DefaultValue("250") String callingCode,
            /** Digits of the national significant number (without trunk prefix) and the leading digits mobile numbers may start with. */
            @DefaultValue("9") int nationalNumberLength,
            @DefaultValue({"7"}) List<String> mobileLeadingDigits,
            @DefaultValue({"MTN_MOMO", "AIRTEL_MONEY"}) List<String> paymentNetworks,
            /** Prefix -> network HINTS only (a prefix never proves the current network because of number portability). */
            @DefaultValue Map<String, String> networkPrefixHints) {}

    public record Outbox(
            /** Master switch for the background worker (the outbox table itself is always written). */
            @DefaultValue("true") boolean workerEnabled,
            @DefaultValue("1s") Duration pollInterval,
            @DefaultValue("20") int batchSize,
            @DefaultValue("4") int concurrency,
            /** A claimed event not finished within this time is considered abandoned and is claimed again. */
            @DefaultValue("2m") Duration lease,
            /** Wall-clock budget for one handler run (must be < lease). */
            @DefaultValue("60s") Duration handlerTimeout,
            @DefaultValue("20s") Duration shutdownGrace,
            @DefaultValue("14d") Duration completedRetention,
            /** Health: the worker loop must tick at least this often (times pollInterval). */
            @DefaultValue("30s") Duration maxTickGap,
            @DefaultValue Policy defaultPolicy,
            @DefaultValue Map<String, Policy> policies) {
        public Policy policyFor(String type) {
            return policies == null ? defaultPolicy : policies.getOrDefault(type, defaultPolicy);
        }
    }

    public record Policy(
            @DefaultValue("8") int maxAttempts,
            @DefaultValue("5s") Duration baseDelay,
            @DefaultValue("15m") Duration maxDelay,
            /** +/- fraction applied to each delay, 0.2 = +/-20%. */
            @DefaultValue("0.2") double jitter) {}

    public record Pricing(
            @DefaultValue({"USD", "EUR", "GBP", "RWF", "KES", "UGX", "TZS", "NGN", "GHS", "ZAR", "CAD", "AUD", "INR"})
                    List<String> supportedCurrencies) {}

    public record Procurement(@DefaultValue("false") boolean simulatedSupplierEnabled) {}

    public record Scheduling(@DefaultValue("true") boolean enabled) {}

    public record Dev(@DefaultValue("false") boolean enabled, @DefaultValue("false") boolean seed) {}

    public record Bootstrap(@DefaultValue("") String adminEmail, @DefaultValue("") String adminPassword) {}

    /** Credentials for retailers whose catalog API needs them. Empty means "not integrated". */
    public record Ecommerce(@DefaultValue Map<String, ProviderCredentials> providers) {}

    public record ProviderCredentials(String baseUrl, String accessToken, String clientId, String clientSecret) {
        public boolean configured() {
            return accessToken != null && !accessToken.isBlank();
        }
    }
}
