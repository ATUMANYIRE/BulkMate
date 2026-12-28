package com.bulkmate.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.groups.GroupLifecycleService;
import com.bulkmate.outbox.OutboxProcessor;
import com.bulkmate.payments.PaymentReconciliationService;
import com.bulkmate.payments.SimulatedPaymentProvider;
import com.bulkmate.suppliers.SimulatedSupplierProvider;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Builders for the group-buying scenarios: catalog rows, users with roles, suppliers, groups, payments. */
public abstract class FlowSupport extends IntegrationTest {
    @Autowired protected TestApi api;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected MutableClock clock;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected SimulatedPaymentProvider simPay;
    @Autowired protected SimulatedSupplierProvider simSupplier;
    @Autowired protected GroupLifecycleService lifecycle;
    @Autowired protected PaymentReconciliationService reconciliation;
    @Autowired protected OutboxProcessor outbox;

    protected TestUser admin() {
        TestUser u = api.registerVerified("admin");
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'ADMIN')", u.id);
        return u;
    }

    protected TestUser superAdmin() {
        TestUser u = api.registerVerified("super");
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SUPER_ADMIN')", u.id);
        return u;
    }

    /** One product + variant + store listing (advertised price 20.00 USD) inserted directly; ingestion is covered by ProductCatalogIT. */
    protected UUID variant() {
        UUID product = UUID.randomUUID(), variant = UUID.randomUUID();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO products (id, name, family_key, brand, brand_key) VALUES (?, ?, ?, 'Acme', 'acme')", product, "Acme Rice " + tag, "rice-" + tag);
        jdbc.update("INSERT INTO product_variants (id, product_id, name, variant_key) VALUES (?, ?, '25kg bag', ?)", variant, product, "25kg-" + tag);
        jdbc.update("INSERT INTO product_listings (id, product_id, variant_id, provider_code, store_host, canonical_url, source_url, title, advertised_price, currency, "
                + "extraction_source, extraction_confidence, extracted_at) VALUES (?, ?, ?, 'GENERIC', 'shop.example', ?, ?, 'Acme Rice', 20.0000, 'USD', 'JSON_LD', 0.9, now())",
                UUID.randomUUID(), product, variant, "https://shop.example/p/" + tag, "https://shop.example/p/" + tag);
        return variant;
    }

    protected Map<String, Object> groupBody(UUID variant, int target) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("title", "Bulk rice " + UUID.randomUUID().toString().substring(0, 5));
        b.put("description", "Group buy");
        b.put("variantId", variant);
        b.put("targetQuantity", target);
        b.put("minParticipants", 1);
        b.put("currency", "USD");
        b.put("lockPolicy", "ON_TARGET");
        b.put("deadline", clock.instant().plus(Duration.ofDays(10)).toString());
        b.put("paymentWindowHours", 24);
        b.put("fulfillmentType", "PICKUP");
        b.put("pickupLocation", "Kigali hub");
        b.put("tiers", List.of(Map.of("minQuantity", 1, "unitPrice", "10.00"), Map.of("minQuantity", 50, "unitPrice", "8.00"), Map.of("minQuantity", 100, "unitPrice", "6.50")));
        b.put("publish", true);
        return b;
    }

    protected UUID openGroup(TestUser organizer, UUID variant, int target) {
        return openGroup(organizer, groupBody(variant, target));
    }

    protected UUID openGroup(TestUser organizer, Map<String, Object> body) {
        Res r = api.post(organizer, "/api/v1/groups", body);
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return r.id();
    }

    protected Res join(TestUser u, UUID group, int qty) {
        return api.post(u, "/api/v1/groups/" + group + "/commitments", Map.of("quantity", qty));
    }

    protected UUID joined(TestUser u, UUID group, int qty) {
        Res r = join(u, group, qty);
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return r.id();
    }

    protected Res group(UUID id) {
        return api.get("/api/v1/groups/" + id);
    }

    protected String groupStatus(UUID id) {
        return group(id).str("status");
    }

    protected Res commitment(TestUser u, UUID id) {
        return api.get(u, "/api/v1/commitments/" + id);
    }

    protected UUID intentOf(TestUser u, UUID commitment) {
        String id = commitment(u, commitment).json().path("paymentIntentId").asText();
        assertThat(id).as("payment intent for commitment").isNotBlank();
        return UUID.fromString(id);
    }

    protected Res pay(TestUser u, UUID commitment, String outcome) {
        return api.post(u, "/api/v1/payments/intents/" + intentOf(u, commitment) + "/simulate", Map.of("outcome", outcome));
    }

    protected void payOk(TestUser u, UUID commitment) {
        Res r = pay(u, commitment, "SUCCESS");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.str("result")).isEqualTo("PAID");
    }

    public record Supplier(TestUser user, UUID id) {}

    protected Supplier activeSupplier(TestUser admin, UUID variant, String mode) {
        TestUser u = api.registerVerified("supplier");
        Res r = api.post(u, "/api/v1/suppliers/register", Map.of("businessName", "Supplier " + u.email.substring(0, 12), "contactEmail", u.email, "countryCode", "RW"));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        UUID id = r.id();
        assertThat(api.post(admin, "/api/v1/admin/suppliers/" + id + "/approve", null).status()).isEqualTo(200);
        if (!"MANUAL".equals(mode)) assertThat(api.put(admin, "/api/v1/admin/suppliers/" + id + "/integration-mode", Map.of("mode", mode)).status()).isEqualTo(200);
        assertThat(api.post(u, "/api/v1/suppliers/me/listings", Map.of("variantId", variant, "minOrderQuantity", 10)).status()).isEqualTo(201);
        return new Supplier(u, id);
    }

    protected Res quote(Supplier s, UUID group, String shared, String... tierPairs) {
        List<Map<String, Object>> tiers = new ArrayList<>();
        for (int i = 0; i < tierPairs.length; i += 2) tiers.add(Map.of("minQuantity", Integer.parseInt(tierPairs[i]), "unitPrice", tierPairs[i + 1]));
        return api.post(s.user(), "/api/v1/groups/" + group + "/quotes", Map.of("minOrderQuantity", 10, "sharedCost", shared, "leadTimeDays", 7,
                "validUntil", clock.instant().plus(Duration.ofDays(30)).toString(), "tiers", tiers));
    }

    protected BigDecimal dec(Res r, String field) {
        return new BigDecimal(r.json().path(field).asText());
    }

    protected BigDecimal at(Res r, String pointer) {
        return new BigDecimal(r.json().at(pointer).asText());
    }

    protected long count(String sql, Object... args) {
        outbox.drain();
        return jdbc.queryForObject(sql, Long.class, args);
    }

    protected void setSetting(TestUser superAdmin, String key, String value) {
        assertThat(api.put(superAdmin, "/api/v1/admin/settings/" + key, Map.of("value", value)).status()).isEqualTo(200);
    }
}
