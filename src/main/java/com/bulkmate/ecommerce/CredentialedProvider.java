package com.bulkmate.ecommerce;

/**
 * Marker for platforms whose full catalog API needs merchant credentials. Credentials come from
 * {@code bulkmate.ecommerce.providers.<key>.*}. Until configured AND implemented, only public page data is used and the
 * provider status endpoint says so.
 */
public interface CredentialedProvider extends EcommerceProvider {
    String credentialKey();

    /** True only if an authenticated API client exists in this build (currently none do). */
    default boolean authenticatedApiImplemented() {
        return false;
    }
}
