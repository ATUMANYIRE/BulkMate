package com.bulkmate.ecommerce;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.ecommerce.adapters.GenericProvider;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** All {@link EcommerceProvider} beans, keyed by code, with runtime enable/disable from the database. New retailers register themselves by being a bean. */
@Component
@RequiredArgsConstructor
public class ProviderRegistry {
    private final List<EcommerceProvider> providers;
    private final EcommerceProviderRepository repo;
    private final BulkMateProperties props;

    public record ProviderStatus(String code, String displayName, String integrationMode, boolean enabled, boolean requiresCredentials,
                                 boolean credentialsConfigured, String authenticatedApi, String notes) {}

    public EcommerceProvider generic() {
        return byCode(GenericProvider.CODE);
    }

    public EcommerceProvider byCode(String code) {
        return providers.stream().filter(p -> p.code().equals(code)).findFirst()
                .orElseThrow(() -> ApiException.notFound("Provider " + code));
    }

    /** Platform-specific providers that are currently enabled (the generic fallback is excluded). */
    @Transactional(readOnly = true)
    public List<EcommerceProvider> enabledSpecific() {
        Map<String, Boolean> enabled = repo.findAll().stream().collect(Collectors.toMap(EcommerceProviderEntity::getCode, EcommerceProviderEntity::isEnabled));
        return providers.stream().filter(p -> !p.code().equals(GenericProvider.CODE)).filter(p -> enabled.getOrDefault(p.code(), false)).toList();
    }

    @Transactional(readOnly = true)
    public List<ProviderStatus> status() {
        Map<String, EcommerceProvider> byCode = providers.stream().collect(Collectors.toMap(EcommerceProvider::code, Function.identity()));
        return repo.findAll().stream().sorted((a, b) -> a.getCode().compareTo(b.getCode())).map(e -> {
            EcommerceProvider impl = byCode.get(e.getCode());
            boolean credentialed = impl instanceof CredentialedProvider;
            boolean configured = credentialed && props.ecommerce().providers().getOrDefault(((CredentialedProvider) impl).credentialKey(),
                    new BulkMateProperties.ProviderCredentials(null, null, null, null)).configured();
            String auth = !credentialed ? "NOT_REQUIRED" : (configured ? "CREDENTIALS_CONFIGURED_CLIENT_NOT_IMPLEMENTED" : "CREDENTIALS_NOT_CONFIGURED");
            return new ProviderStatus(e.getCode(), e.getDisplayName(), e.getIntegrationMode(), e.isEnabled() && impl != null,
                    e.isRequiresCredentials(), configured, auth, e.getNotes());
        }).toList();
    }

    @Transactional
    public ProviderStatus setEnabled(String code, boolean enabled) {
        EcommerceProviderEntity e = repo.findById(code).orElseThrow(() -> ApiException.notFound("Provider " + code));
        if (code.equals(GenericProvider.CODE) && !enabled) throw ApiException.badRequest("GENERIC_REQUIRED", "The generic extractor cannot be disabled");
        e.setEnabled(enabled);
        repo.save(e);
        return status().stream().filter(s -> s.code().equals(code)).findFirst().orElseThrow();
    }
}
