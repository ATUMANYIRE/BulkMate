package com.bulkmate.payments;

import com.bulkmate.common.config.BulkMateProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * LOCAL DEVELOPMENT ONLY. Keeps a ledger in the database, never contacts any processor and moves no money.
 * Webhooks use the same HMAC-SHA256 contract a real provider would, so the real webhook path is exercised.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "bulkmate.payments", name = "simulated-enabled", havingValue = "true")
public class SimulatedPaymentProvider implements PaymentProvider {
    public static final String CODE = "SIMULATED";
    public static final String SIGNATURE_HEADER = "x-bulkmate-signature";
    private final JdbcTemplate jdbc;
    private final BulkMateProperties props;
    private final ObjectMapper mapper;

    /** Failure injection for tests and local experiments: every provider call fails the way a real remote service can. Never present in prod (the provider is refused there). */
    public enum Fault { NONE, TIMEOUT, SERVER_ERROR, RATE_LIMITED, DNS_FAILURE, REJECTED }

    private volatile Fault fault = Fault.NONE;

    public void injectFault(Fault f) {
        this.fault = f;
    }

    private void maybeFail() {
        switch (fault) {
            case NONE -> { }
            case TIMEOUT -> throw new PaymentProviderException(true, "PROVIDER_TIMEOUT", "Simulated provider timed out");
            case SERVER_ERROR -> throw new PaymentProviderException(true, "PROVIDER_5XX", "Simulated provider answered 503");
            case RATE_LIMITED -> throw new PaymentProviderException(true, "PROVIDER_RATE_LIMITED", "Simulated provider answered 429");
            case DNS_FAILURE -> throw new PaymentProviderException(true, "PROVIDER_UNREACHABLE", "Simulated provider host could not be resolved");
            case REJECTED -> throw new PaymentProviderException(false, "PROVIDER_REJECTED", "Simulated provider refused the request");
        }
    }

    @Override
    public String code() {
        return CODE;
    }

    @Override
    public boolean simulated() {
        return true;
    }

    /** Card-style: a declined payment can be tried again on the same session. */
    @Override
    public boolean retryOnSameSession() {
        return true;
    }

    @Override
    public Session createPayment(CollectionRequest request) {
        maybeFail();
        String ref = "sim_pi_" + UUID.nameUUIDFromBytes(request.merchantReference().getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        jdbc.update("INSERT INTO simulated_ledger (reference, kind, amount, currency, status) VALUES (?, 'PAYMENT', ?, ?, 'REQUIRES_PAYMENT') ON CONFLICT DO NOTHING", ref, request.amount(), request.currency());
        return new Session(ref, "simulated://checkout/" + ref);
    }

    @Override
    public RefundOutcome refund(String idempotencyKey, String providerTransactionId, BigDecimal amount, String currency) {
        maybeFail();
        String ref = "sim_re_" + UUID.nameUUIDFromBytes(idempotencyKey.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        jdbc.update("INSERT INTO simulated_ledger (reference, kind, parent_ref, amount, currency, status) VALUES (?, 'REFUND', ?, ?, ?, 'SUCCEEDED') ON CONFLICT DO NOTHING",
                ref, providerTransactionId, amount, currency);
        return new RefundOutcome(true, ref, null);
    }

    @Override
    public Status fetchStatus(String reference) {
        maybeFail();
        List<Status> rows = jdbc.query("SELECT status, amount, currency FROM simulated_ledger WHERE reference = ? AND kind = 'PAYMENT'",
                (rs, i) -> new Status("SUCCEEDED".equals(rs.getString(1)) ? State.PAID : "FAILED".equals(rs.getString(1)) ? State.FAILED : State.PENDING,
                        "SUCCEEDED".equals(rs.getString(1)) ? txId(reference) : null, rs.getBigDecimal(2), rs.getString(3), null), reference);
        return rows.isEmpty() ? Status.unknown() : rows.get(0);
    }

    /** Dev/test hook: records the outcome in the ledger like a processor would, without sending any webhook. */
    public void settleInLedger(String reference, boolean success) {
        jdbc.update("UPDATE simulated_ledger SET status = ?, updated_at = now() WHERE reference = ? AND kind = 'PAYMENT'", success ? "SUCCEEDED" : "FAILED", reference);
    }

    public static String txId(String reference) {
        return "sim_tx_" + reference.substring("sim_pi_".length());
    }

    /** Body + signature for a simulated processor event; the controller posts it through the real webhook handler. */
    public Signed signedEvent(String eventId, String type, String reference, String txId, BigDecimal amount, String currency, String failureCode) {
        return signedEvent(eventId, type, reference, txId, amount, currency, failureCode, null);
    }

    public Signed signedEvent(String eventId, String type, String reference, String txId, BigDecimal amount, String currency, String failureCode, String merchantReference) {
        try {
            var n = mapper.createObjectNode().put("eventId", eventId).put("type", type).put("reference", reference).put("transactionId", txId)
                    .put("amount", amount == null ? null : amount.toPlainString()).put("currency", currency).put("failureCode", failureCode)
                    .put("merchantReference", merchantReference);
            byte[] body = mapper.writeValueAsBytes(n);
            return new Signed(body, sign(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public record Signed(byte[] body, String signature) {}

    @Override
    public ProviderEvent parseWebhook(byte[] raw, Map<String, String> headers) {
        String given = headers.get(SIGNATURE_HEADER);
        if (given == null || !MessageDigest.isEqual(sign(raw).getBytes(StandardCharsets.UTF_8), given.trim().toLowerCase().getBytes(StandardCharsets.UTF_8))) {
            throw new InvalidWebhookException("bad signature");
        }
        try {
            JsonNode n = mapper.readTree(raw);
            String type = n.path("type").asText("");
            EventType t = switch (type) {
                case "payment.succeeded" -> EventType.PAYMENT_SUCCEEDED;
                case "payment.failed" -> EventType.PAYMENT_FAILED;
                case "refund.succeeded" -> EventType.REFUND_SUCCEEDED;
                default -> EventType.IGNORED;
            };
            String eventId = n.path("eventId").asText("");
            if (eventId.isBlank()) throw new InvalidWebhookException("missing eventId");
            BigDecimal amount = n.hasNonNull("amount") ? new BigDecimal(n.get("amount").asText()) : null;
            return new ProviderEvent(eventId, t, n.path("reference").asText(null), n.path("transactionId").asText(null), amount,
                    n.path("currency").asText(null), n.path("failureCode").asText(null), n.hasNonNull("merchantReference") ? n.get("merchantReference").asText() : null);
        } catch (InvalidWebhookException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidWebhookException("malformed body");
        }
    }

    private String sign(byte[] body) {
        String secret = props.payments().simulatedWebhookSecret();
        if (secret.isBlank()) throw new IllegalStateException("bulkmate.payments.simulated-webhook-secret is not set");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
