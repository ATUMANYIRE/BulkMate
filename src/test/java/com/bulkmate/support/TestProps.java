package com.bulkmate.support;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.config.BulkMateProperties.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public final class TestProps {
    private TestProps() {}

    public static BulkMateProperties fetch(List<String> trusted, boolean robots, long maxBytes, Duration read, Duration total) {
        return new BulkMateProperties("http://localhost:3000",
                new Security("unit-test-secret-unit-test-secret-1234", "bulkmate", Duration.ofMinutes(15), Duration.ofDays(30), Duration.ofHours(1),
                        Duration.ofHours(48), true, 5, Duration.ofMinutes(15), 4, List.of("http://localhost:3000"), 1_048_576,
                        false, "", "BulkMate", Duration.ofMinutes(10)),
                new Fetch("BulkMateBot/1.0 (test)", Duration.ofSeconds(2), read, total, maxBytes, 4, List.of(80, 443), trusted, robots, Duration.ofHours(1), Duration.ofHours(24)),
                new RateLimit(true, 20, 300, 10, 600), new Payments("SIMULATED", true, "secret", Duration.ofSeconds(10), 2, "",
                        new Recovery("ALL_OR_REFUND", Duration.ZERO, Duration.ofHours(6), 2, Duration.ofHours(24)), Map.of()),
                new Pricing(List.of("USD", "RWF", "EUR")), new Procurement(true), new Scheduling(false), new Dev(true, false), new Bootstrap("", ""),
                new Ecommerce(Map.of()),
                new Outbox(false, Duration.ofSeconds(1), 20, 4, Duration.ofMinutes(2), Duration.ofSeconds(60), Duration.ofSeconds(5), Duration.ofDays(14),
                        Duration.ofSeconds(30), new Policy(8, Duration.ofSeconds(5), Duration.ofMinutes(15), 0.2), Map.of()),
                new Market("RW", "RWF", "Africa/Kigali", "250", 9, List.of("7"), List.of("MTN_MOMO", "AIRTEL_MONEY"), Map.of()));
    }

    public static BulkMateProperties strict() {
        return fetch(List.of(), true, 2_097_152, Duration.ofSeconds(8), Duration.ofSeconds(15));
    }

    public static BulkMateProperties localStore(boolean robots) {
        return fetch(List.of("127.0.0.1"), robots, 200_000, Duration.ofMillis(800), Duration.ofSeconds(5));
    }
}
