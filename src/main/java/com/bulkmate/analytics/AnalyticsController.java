package com.bulkmate.analytics;

import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/analytics")
@RequiredArgsConstructor
public class AnalyticsController {
    private final AnalyticsService analytics;

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        return analytics.overview();
    }

    @GetMapping("/groups")
    public Map<String, Object> groups() {
        return analytics.groups();
    }

    @GetMapping("/categories")
    public List<Map<String, Object>> categories(@RequestParam(defaultValue = "10") int limit) {
        return analytics.popularCategories(limit);
    }

    @GetMapping("/suppliers")
    public List<Map<String, Object>> suppliers() {
        return analytics.supplierPerformance();
    }
}
