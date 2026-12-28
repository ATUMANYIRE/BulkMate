package com.bulkmate.payments;

import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** One row per collection request sent to a provider, so a callback for an older attempt still finds its intent. */
@Component
@RequiredArgsConstructor
public class PaymentAttempts {
    private final JdbcTemplate jdbc;

    public static String merchantReference(PaymentIntent i, int attempt) {
        return attempt == 1 ? i.getIdempotencyKey() : i.getIdempotencyKey() + ":a" + attempt;
    }

    public void begin(UUID intentId, int attempt, String merchantReference) {
        jdbc.update("INSERT INTO payment_attempts (id, intent_id, attempt, merchant_reference, status) VALUES (?, ?, ?, ?, 'INITIATING') ON CONFLICT DO NOTHING",
                UUID.randomUUID(), intentId, attempt, merchantReference);
    }

    public void accepted(UUID intentId, int attempt, String providerReference) {
        jdbc.update("UPDATE payment_attempts SET provider_reference = ?, status = CASE WHEN status = 'INITIATING' THEN 'PENDING' ELSE status END, updated_at = now() "
                + "WHERE intent_id = ? AND attempt = ?", providerReference, intentId, attempt);
    }

    public void finished(UUID intentId, String providerReferenceOrMerchantReference, String status, String failureCode) {
        jdbc.update("UPDATE payment_attempts SET status = ?, failure_code = ?, updated_at = now() WHERE intent_id = ? AND (provider_reference = ? OR merchant_reference = ?)",
                status, failureCode, intentId, providerReferenceOrMerchantReference, providerReferenceOrMerchantReference);
    }

    public void failLatest(UUID intentId, int attempt, String failureCode) {
        jdbc.update("UPDATE payment_attempts SET status = 'FAILED', failure_code = ?, updated_at = now() WHERE intent_id = ? AND attempt = ? AND status IN ('INITIATING', 'PENDING')",
                failureCode, intentId, attempt);
    }

    public void closeOpen(UUID intentId) {
        jdbc.update("UPDATE payment_attempts SET status = 'EXPIRED', updated_at = now() WHERE intent_id = ? AND status IN ('INITIATING', 'PENDING')", intentId);
    }

    /** Matches a callback's reference against what the provider calls the attempt OR what we called it. */
    public Optional<UUID> intentFor(String reference) {
        if (reference == null) return Optional.empty();
        return jdbc.query("SELECT intent_id FROM payment_attempts WHERE provider_reference = ? OR merchant_reference = ? LIMIT 1", (rs, i) -> rs.getObject(1, UUID.class),
                reference, reference).stream().findFirst();
    }
}
