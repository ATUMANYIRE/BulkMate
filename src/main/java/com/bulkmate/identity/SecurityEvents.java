package com.bulkmate.identity;

import com.bulkmate.common.audit.AuditService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * One place for security-relevant events: written to the audit log (own transaction, so it survives a rolled-back request), counted
 * in {@code bulkmate.security.events{type}} for alerting, and logged on a dedicated logger ({@code SECURITY}) that can be shipped separately.
 * Details never contain passwords, tokens, TOTP codes or secrets.
 */
@Component
@RequiredArgsConstructor
public class SecurityEvents {
    private static final Logger log = LoggerFactory.getLogger("SECURITY");
    private final AuditService audit;
    private final MeterRegistry metrics;

    public void record(String type, UUID userId, String ip, Map<String, Object> details) {
        metrics.counter("bulkmate.security.events", "type", type).increment();
        Map<String, Object> d = new HashMap<>(details == null ? Map.of() : details);
        if (ip != null) d.put("ip", ip);
        audit.recordIndependent(userId, type, "User", userId, d);
        log.warn("security_event type={} user={} ip={}", type, userId, ip);
    }
}
