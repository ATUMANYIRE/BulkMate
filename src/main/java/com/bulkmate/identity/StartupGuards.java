package com.bulkmate.identity;

import com.bulkmate.common.config.BulkMateProperties;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/** Refuses to boot a production profile with development-only switches enabled. */
@Component
@RequiredArgsConstructor
public class StartupGuards {
    private final Environment env;
    private final BulkMateProperties props;

    @PostConstruct
    public void check() {
        if (!env.acceptsProfiles(Profiles.of("prod"))) return;
        require(!props.payments().simulatedEnabled(), "bulkmate.payments.simulated-enabled must be false in prod");
        require(!props.procurement().simulatedSupplierEnabled(), "bulkmate.procurement.simulated-supplier-enabled must be false in prod");
        require(!props.dev().enabled() && !props.dev().seed(), "dev endpoints and seed data must be disabled in prod");
        require(props.fetch().trustedHosts().isEmpty(), "bulkmate.fetch.trusted-hosts must be empty in prod (SSRF allow-list for local stores)");
        require(!props.security().jwtSecret().contains("dev-only"), "JWT_SECRET must not be a development value");
        require(props.security().bcryptStrength() >= 10, "bcrypt strength must be >= 10 in prod");
        props.payments().providers().forEach((code, p) -> {
            if (!p.enabled()) return;
            require(p.production(), "payment provider " + code + " is enabled with a non-production environment");
            require(https(p.baseUrl()) && https(p.callbackUrl()), "payment provider " + code + " needs https base-url and callback-url");
            require(p.hasCredentials(), "payment provider " + code + " has missing or blank credentials");
        });
        require(props.security().requireAdminMfa(), "bulkmate.security.require-admin-mfa must be true in prod");
        require(props.security().mfaEncryptionKey().length() >= 32 && !props.security().mfaEncryptionKey().contains("dev-only"), "MFA_ENCRYPTION_KEY must be a 32+ character secret in prod");
    }

    private static boolean https(String url) {
        return url != null && url.startsWith("https://") && url.length() > "https://".length();
    }

    private void require(boolean ok, String msg) {
        if (!ok) throw new IllegalStateException("Unsafe production configuration: " + msg);
    }
}
