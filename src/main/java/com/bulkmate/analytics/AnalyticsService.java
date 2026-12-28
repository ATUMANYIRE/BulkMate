package com.bulkmate.analytics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only aggregates computed in SQL. Money is reported per currency, never summed across currencies. */
@Service
@RequiredArgsConstructor
public class AnalyticsService {
    private final JdbcTemplate jdbc;

    @Transactional(readOnly = true)
    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("users", jdbc.queryForObject("SELECT count(*) FROM users", Long.class));
        out.put("suppliers", jdbc.queryForObject("SELECT count(*) FROM suppliers WHERE status = 'ACTIVE'", Long.class));
        out.put("groups", groups());
        out.put("participants", jdbc.queryForObject("SELECT count(DISTINCT user_id) FROM commitments WHERE status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID','FULFILLED')", Long.class));
        out.put("committedQuantityInOpenGroups", jdbc.queryForObject(
                "SELECT COALESCE(SUM(committed_quantity), 0) FROM buying_groups WHERE status IN ('OPEN','TARGET_REACHED')", Long.class));
        out.put("transactionVolume", perCurrency("SELECT currency, COALESCE(SUM(amount), 0) AS amount FROM payment_transactions WHERE status = 'SUCCEEDED' GROUP BY currency ORDER BY currency"));
        out.put("refundVolume", perCurrency("SELECT currency, COALESCE(SUM(amount), 0) AS amount FROM refunds WHERE status = 'SUCCEEDED' GROUP BY currency ORDER BY currency"));
        out.put("savings", jdbc.queryForList("SELECT currency, COALESCE(SUM(estimated_savings), 0) AS estimated, COALESCE(SUM(quoted_savings), 0) AS quoted, "
                + "COALESCE(SUM(verified_savings), 0) AS verified FROM buying_groups GROUP BY currency ORDER BY currency"));
        out.put("openFraudFlags", jdbc.queryForObject("SELECT count(*) FROM fraud_flags WHERE status = 'OPEN'", Long.class));
        out.put("openDisputes", jdbc.queryForObject("SELECT count(*) FROM disputes WHERE status IN ('OPEN','INVESTIGATING')", Long.class));
        out.put("openFulfillmentExceptions", jdbc.queryForObject("SELECT count(*) FROM fulfillment_exceptions WHERE status = 'OPEN'", Long.class));
        out.put("simulatedPaymentsIncluded", jdbc.queryForObject("SELECT count(*) > 0 FROM payment_transactions WHERE simulated", Boolean.class));
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> groups() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        jdbc.query("SELECT status, count(*) AS n FROM buying_groups GROUP BY status ORDER BY status", rs -> {
            byStatus.put(rs.getString("status"), rs.getLong("n"));
        });
        long completed = byStatus.getOrDefault("COMPLETED", 0L), failed = byStatus.getOrDefault("FAILED", 0L);
        long active = byStatus.entrySet().stream().filter(e -> !List.of("DRAFT", "COMPLETED", "FAILED", "CANCELLED").contains(e.getKey())).mapToLong(Map.Entry::getValue).sum();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byStatus", byStatus);
        out.put("active", active);
        out.put("successful", completed);
        out.put("failed", failed);
        out.put("cancelled", byStatus.getOrDefault("CANCELLED", 0L));
        out.put("successRate", completed + failed == 0 ? null : Math.round(10000.0 * completed / (completed + failed)) / 10000.0);
        return out;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> popularCategories(int limit) {
        return jdbc.queryForList("SELECT c.id AS \"categoryId\", c.name, count(g.id) AS groups, COALESCE(SUM(g.committed_quantity), 0) AS \"committedQuantity\" "
                + "FROM buying_groups g JOIN product_variants v ON v.id = g.variant_id JOIN products p ON p.id = v.product_id JOIN categories c ON c.id = p.category_id "
                + "WHERE g.status <> 'DRAFT' GROUP BY c.id, c.name ORDER BY groups DESC, c.name LIMIT ?", Math.min(Math.max(limit, 1), 50));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> supplierPerformance() {
        return jdbc.queryForList("SELECT s.id AS \"supplierId\", s.business_name AS \"businessName\", s.status, s.total_orders AS \"totalOrders\", s.completed_orders AS \"completedOrders\", "
                + "s.failed_orders AS \"failedOrders\", CASE WHEN s.completed_orders + s.failed_orders = 0 THEN NULL ELSE ROUND(s.completed_orders::numeric / (s.completed_orders + s.failed_orders), 4) END AS reliability, "
                + "(SELECT ROUND(AVG(r.rating), 2) FROM reviews r WHERE r.supplier_id = s.id) AS \"averageRating\", "
                + "(SELECT count(*) FROM reviews r WHERE r.supplier_id = s.id) AS \"reviewCount\" FROM suppliers s ORDER BY s.completed_orders DESC, s.business_name LIMIT 200");
    }

    private List<Map<String, Object>> perCurrency(String sql) {
        return jdbc.queryForList(sql);
    }
}
