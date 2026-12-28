package com.bulkmate.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Delivery fulfilment, exceptions, disputes, reviews and the notifications that accompany the flow. */
class FulfillmentIT extends FlowSupport {

    private UUID orderOf(TestUser u) {
        return UUID.fromString(api.get(u, "/api/v1/orders").json().at("/items/0/id").asText());
    }

    private void address(TestUser u) {
        assertThat(api.post(u, "/api/v1/users/me/addresses", Map.of("recipientName", u.email.substring(0, 5), "line1", "KG 9 Ave", "city", "Kigali", "countryCode", "RW", "makeDefault", true)).status()).isEqualTo(201);
    }

    @Test
    void deliveryFlow_withExceptionsDisputesReviewsAndNotifications() {
        TestUser admin = admin(), org = api.registerVerified("organizer");
        TestUser a = api.registerVerified("alice"), b = api.registerVerified("bob"), c = api.registerVerified("carol");
        List.of(a, b, c).forEach(this::address);
        UUID variant = variant();
        Map<String, Object> body = groupBody(variant, 20);
        body.put("fulfillmentType", "DELIVERY");
        body.remove("pickupLocation");
        UUID group = openGroup(org, body);
        Supplier s = activeSupplier(admin, variant, "SIMULATED");
        assertThat(api.post(org, "/api/v1/groups/" + group + "/quotes/" + quote(s, group, "0", "1", "10.00").id() + "/accept", null).status()).isEqualTo(200);
        UUID ca = joined(a, group, 10), cb = joined(b, group, 5), cc = joined(c, group, 5);

        // notifications are delivered after commit, asynchronously, once each
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            Res n = api.get(a, "/api/v1/notifications");
            assertThat(n.json().findValuesAsText("type")).contains("COMMITMENT_CREATED", "TARGET_REACHED", "PAYMENT_REQUESTED");
        });
        assertThat(api.get(a, "/api/v1/notifications/unread-count").json().path("unread").asLong()).isGreaterThanOrEqualTo(3);
        String first = api.get(a, "/api/v1/notifications").json().at("/items/0/id").asText();
        assertThat(api.post(a, "/api/v1/notifications/" + first + "/read", null).json().path("readAt").asText()).isNotBlank();
        assertThat(api.post(b, "/api/v1/notifications/" + first + "/read", null).status()).as("not yours").isEqualTo(404);
        assertThat(api.post(a, "/api/v1/notifications/read-all", null).status()).isEqualTo(200);
        assertThat(api.get(a, "/api/v1/notifications/unread-count").json().path("unread").asLong()).isZero();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(api.get("/api/v1/dev/emails").json().findValuesAsText("to")).contains(a.email));
        assertThat(api.get("/api/v1/dev/emails").json().findValuesAsText("subject")).anyMatch(x -> x.contains("Payment requested"));
        assertThat(count("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'PAYMENT_REQUESTED'", a.id)).as("one payment request per intent").isEqualTo(1);

        payOk(a, ca);
        payOk(b, cb);
        payOk(c, cc);
        assertThat(groupStatus(group)).isEqualTo("DISTRIBUTING");
        Res oa = api.get(a, "/api/v1/orders/" + orderOf(a));
        assertThat(oa.json().at("/deliveryAddress/city").asText()).isEqualTo("Kigali");

        // shipping rules
        assertThat(api.post(a, "/api/v1/orders/" + orderOf(a) + "/ship", Map.of()).status()).isEqualTo(403);
        assertThat(api.post(org, "/api/v1/orders/" + orderOf(a) + "/ready-for-pickup", null).str("code")).isEqualTo("NOT_A_PICKUP_ORDER");
        assertThat(api.post(org, "/api/v1/orders/" + orderOf(a) + "/deliver", null).str("code")).as("must ship first").isEqualTo("ORDER_NOT_IN_TRANSIT");
        for (TestUser u : List.of(a, b, c)) {
            Res r = api.post(org, "/api/v1/orders/" + orderOf(u) + "/ship", Map.of("carrier", "DHL", "trackingNumber", "TRK-" + u.id.toString().substring(0, 6)));
            assertThat(r.status()).as(r.raw()).isEqualTo(200);
            assertThat(r.str("status")).isEqualTo("SHIPPED");
            assertThat(r.json().at("/shipments/0/status").asText()).isEqualTo("IN_TRANSIT");
        }
        assertThat(api.post(org, "/api/v1/orders/" + orderOf(a) + "/ship", Map.of()).status()).as("already shipped").isEqualTo(409);

        // alice and carol receive their goods; bob's parcel is lost
        assertThat(api.post(b, "/api/v1/orders/" + orderOf(a) + "/confirm-receipt", null).status()).as("only the buyer confirms receipt").isEqualTo(404);
        assertThat(api.post(a, "/api/v1/orders/" + orderOf(a) + "/confirm-receipt", null).str("status")).isEqualTo("DELIVERED");
        assertThat(api.post(c, "/api/v1/orders/" + orderOf(c) + "/confirm-receipt", null).str("status")).isEqualTo("DELIVERED");
        Res ex = api.post(b, "/api/v1/orders/" + orderOf(b) + "/exceptions", Map.of("type", "LOST", "description", "Never arrived"));
        assertThat(ex.status()).as(ex.raw()).isEqualTo(201);
        assertThat(api.get(b, "/api/v1/orders/" + orderOf(b)).str("status")).isEqualTo("EXCEPTION");
        assertThat(groupStatus(group)).as("one order unresolved").isEqualTo("DISTRIBUTING");
        assertThat(api.post(b, "/api/v1/admin/exceptions/" + ex.id() + "/resolve", Map.of("refund", true)).status()).isEqualTo(403);
        assertThat(api.get(admin, "/api/v1/admin/exceptions").json().findValuesAsText("id")).contains(ex.id().toString());
        Res resolved = api.post(admin, "/api/v1/admin/exceptions/" + ex.id() + "/resolve", Map.of("refund", true, "note", "Carrier lost parcel"));
        assertThat(resolved.str("status")).isEqualTo("RESOLVED");
        assertThat(api.get(b, "/api/v1/orders/" + orderOf(b)).str("status")).isEqualTo("REFUNDED");
        assertThat(api.get(b, "/api/v1/payments/intents/" + intentOf(b, cb)).str("status")).isEqualTo("REFUNDED");
        assertThat(groupStatus(group)).as("every order is now terminal").isEqualTo("COMPLETED");
        assertThat(api.post(admin, "/api/v1/admin/exceptions/" + ex.id() + "/resolve", Map.of("refund", true)).status()).as("resolve once").isEqualTo(409);

        // reviews: delivered buyers only, once, and they feed the supplier's public profile
        assertThat(api.post(b, "/api/v1/orders/" + orderOf(b) + "/review", Map.of("rating", 1)).str("code")).isEqualTo("ORDER_NOT_DELIVERED");
        assertThat(api.post(a, "/api/v1/orders/" + orderOf(a) + "/review", Map.of("rating", 6)).status()).isEqualTo(400);
        assertThat(api.post(a, "/api/v1/orders/" + orderOf(c) + "/review", Map.of("rating", 5)).status()).as("someone else's order").isEqualTo(404);
        assertThat(api.post(a, "/api/v1/orders/" + orderOf(a) + "/review", Map.of("rating", 5, "comment", "Great")).status()).isEqualTo(201);
        assertThat(api.post(a, "/api/v1/orders/" + orderOf(a) + "/review", Map.of("rating", 4)).str("code")).isEqualTo("ALREADY_REVIEWED");
        assertThat(api.post(c, "/api/v1/orders/" + orderOf(c) + "/review", Map.of("rating", 4)).status()).isEqualTo(201);
        Res profile = api.get(a, "/api/v1/suppliers/" + s.id());
        assertThat(profile.json().path("reviewCount").asInt()).isEqualTo(2);
        assertThat(profile.json().path("averageRating").asDouble()).isEqualTo(4.5);
        assertThat(profile.json().has("contactEmail")).as("public profile hides contact details").isFalse();
        assertThat(api.get(a, "/api/v1/suppliers/" + s.id() + "/reviews").json().path("totalElements").asInt()).isEqualTo(2);

        // dispute on a delivered order -> admin refunds
        Res d = api.post(a, "/api/v1/orders/" + orderOf(a) + "/disputes", Map.of("reason", "Item not as described"));
        assertThat(d.status()).as(d.raw()).isEqualTo(201);
        assertThat(api.post(a, "/api/v1/orders/" + orderOf(a) + "/disputes", Map.of("reason", "again")).str("code")).isEqualTo("DISPUTE_ALREADY_OPEN");
        assertThat(api.get(admin, "/api/v1/admin/disputes?status=OPEN").json().findValuesAsText("id")).contains(d.id().toString());
        assertThat(api.post(admin, "/api/v1/admin/disputes/" + d.id() + "/resolve", Map.of("refund", true, "note", "Refund agreed")).str("status")).isEqualTo("RESOLVED_REFUND");
        assertThat(api.get(a, "/api/v1/orders/" + orderOf(a)).str("status")).isEqualTo("REFUNDED");
        assertThat(commitment(a, ca).str("status")).isEqualTo("REFUNDED");
        assertThat(api.get(a, "/api/v1/payments/intents/" + intentOf(a, ca) + "/refunds").json().at("/0/reason").asText()).isEqualTo("DISPUTE");

        // analytics reflect the activity, split by currency, with simulated money flagged
        Res overview = api.get(admin, "/api/v1/admin/analytics/overview");
        assertThat(overview.json().at("/groups/successful").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(overview.json().path("simulatedPaymentsIncluded").asBoolean()).isTrue();
        assertThat(api.get(admin, "/api/v1/admin/analytics/suppliers").json().findValuesAsText("supplierId")).contains(s.id().toString());
        assertThat(api.get(admin, "/api/v1/admin/analytics/categories").status()).isEqualTo(200);
        assertThat(api.get(admin, "/api/v1/admin/audit-logs?action=EXCEPTION_RESOLVED").json().path("totalElements").asInt()).isGreaterThanOrEqualTo(1);
    }
}
