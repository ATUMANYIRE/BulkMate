package com.bulkmate.performance;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import jakarta.persistence.EntityManagerFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Guards against N+1 queries: the number of SQL statements a read endpoint issues must not grow with the number of rows it returns.
 * Each endpoint is measured with a few rows and again with many more; the difference must stay within a small constant.
 * The measured counts are written to build/query-counts.txt for docs/PERFORMANCE.md.
 */
class QueryCountIT extends FlowSupport {
    private static final int SLACK = 6;
    @Autowired EntityManagerFactory emf;

    private TestUser organizer, buyer, buyer2, admin;
    private final List<UUID> groups = new ArrayList<>();

    private long statements(java.util.function.Supplier<Res> call) {
        var stats = emf.unwrap(SessionFactory.class).getStatistics();
        Res warm = call.get();
        assertThat(warm.status()).as(warm.raw()).isEqualTo(200);
        stats.clear();
        call.get();
        return stats.getPrepareStatementCount();
    }

    private void addGroups(int n) {
        for (int i = 0; i < n; i++) {
            UUID g = openGroup(organizer, variant(), 1000);
            UUID commitment = joined(buyer, g, 2);
            joined(buyer2, g, 3);
            // an order with a shipment, seeded directly: this test is about how many queries the list issues, not how orders come about
            UUID order = UUID.randomUUID();
            jdbc.update("INSERT INTO orders (id, group_id, user_id, commitment_id, status, quantity, amount_paid, currency, fulfillment_type, pickup_location) "
                    + "VALUES (?, ?, ?, ?, 'SHIPPED', 2, 20.0000, 'USD', 'PICKUP', 'Kigali hub')", order, g, buyer.id, commitment);
            jdbc.update("INSERT INTO shipments (id, order_id, status) VALUES (?, ?, 'IN_TRANSIT')", UUID.randomUUID(), order);
            groups.add(g);
        }
    }

    @Test
    void theGroupListIndexFromEvidenceExists() {
        assertThat(count("SELECT count(*) FROM pg_indexes WHERE indexname = 'ix_groups_created' AND indexdef LIKE '%created_at DESC%'")).isEqualTo(1);
    }

    @Test
    void readEndpointsDoNotIssueMoreQueriesPerRow() throws Exception {
        organizer = api.registerVerified("qorg");
        buyer = api.registerVerified("qb1");
        buyer2 = api.registerVerified("qb2");
        admin = admin();
        Map<String, java.util.function.Supplier<Res>> endpoints = new LinkedHashMap<>();
        endpoints.put("GET /groups (page of 50)", () -> api.get(buyer, "/api/v1/groups?size=50"));
        endpoints.put("GET /commitments (mine)", () -> api.get(buyer, "/api/v1/commitments?size=50"));
        endpoints.put("GET /notifications", () -> api.get(organizer, "/api/v1/notifications?size=50"));
        endpoints.put("GET /products", () -> api.get("/api/v1/products?size=50"));
        endpoints.put("GET /orders (mine)", () -> api.get(buyer, "/api/v1/orders?size=50"));
        endpoints.put("GET /admin/analytics/overview", () -> api.get(admin, "/api/v1/admin/analytics/overview"));
        endpoints.put("GET /admin/analytics/groups", () -> api.get(admin, "/api/v1/admin/analytics/groups"));
        endpoints.put("GET /admin/analytics/categories", () -> api.get(admin, "/api/v1/admin/analytics/categories"));
        endpoints.put("GET /admin/analytics/suppliers", () -> api.get(admin, "/api/v1/admin/analytics/suppliers"));

        addGroups(4);
        Map<String, Long> small = new LinkedHashMap<>();
        endpoints.forEach((k, v) -> small.put(k, statements(v)));
        addGroups(20);
        Map<String, Long> large = new LinkedHashMap<>();
        endpoints.forEach((k, v) -> large.put(k, statements(v)));

        // participants of one group: 2 vs 14 participants
        UUID g = groups.get(0);
        small.put("GET /groups/{id}/participants", statements(() -> api.get(organizer, "/api/v1/groups/" + g + "/participants")));
        for (int i = 0; i < 12; i++) joined(api.registerVerified("qp" + i), g, 1);
        large.put("GET /groups/{id}/participants", statements(() -> api.get(organizer, "/api/v1/groups/" + g + "/participants")));

        // a supplier's quote dashboard: 2 vs 12 quotes
        UUID shared = variant();
        Supplier sup = activeSupplier(admin, shared, "MANUAL");
        for (int i = 0; i < 2; i++) assertThat(quote(sup, openGroup(organizer, shared, 100), "0.00", "1", "9.00").status()).isEqualTo(201);
        small.put("GET /suppliers/me/quotes", statements(() -> api.get(sup.user(), "/api/v1/suppliers/me/quotes")));
        for (int i = 0; i < 10; i++) assertThat(quote(sup, openGroup(organizer, shared, 100), "0.00", "1", "9.00").status()).isEqualTo(201);
        large.put("GET /suppliers/me/quotes", statements(() -> api.get(sup.user(), "/api/v1/suppliers/me/quotes")));

        StringBuilder out = new StringBuilder("endpoint | statements with few rows | statements with many rows\n");
        List<String> grew = new ArrayList<>();
        small.forEach((k, s) -> {
            out.append(k).append(" | ").append(s).append(" | ").append(large.get(k)).append('\n');
            if (large.get(k) - s > SLACK) grew.add(k + ": " + s + " -> " + large.get(k));
        });
        Files.writeString(Path.of("build/query-counts.txt"), out.toString());
        assertThat(grew).as("endpoints whose statement count grows with the row count:%n%s", out).isEmpty();
    }
}
