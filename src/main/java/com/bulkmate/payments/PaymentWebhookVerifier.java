package com.bulkmate.payments;

import java.util.Map;

/** Provider-specific callback authentication. Callback contents are untrusted until this has verified them. */
public interface PaymentWebhookVerifier {
    /** Verifies the authenticity of the RAW body (signature, or whatever the provider documents) and parses it. Throws {@link PaymentProvider.InvalidWebhookException} otherwise. */
    PaymentProvider.ProviderEvent parseWebhook(byte[] rawBody, Map<String, String> headers);
}
