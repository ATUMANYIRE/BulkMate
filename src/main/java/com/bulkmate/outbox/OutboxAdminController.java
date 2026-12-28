package com.bulkmate.outbox;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.identity.AuthenticatedUser;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Operator view of the queue. Reachable by ADMIN/SUPER_ADMIN only (the /api/v1/admin/** rule). Payloads are never returned. */
@RestController
@RequestMapping("/api/v1/admin/outbox")
@RequiredArgsConstructor
public class OutboxAdminController {
    private final OutboxStore store;
    private final OutboxService service;
    private final OutboxMetrics metrics;
    private final Clock clock;

    @GetMapping
    public PageResponse<OutboxStore.Row> list(@RequestParam(required = false) OutboxStatus status, @RequestParam(required = false) OutboxEventType type,
                                              @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        int s = Math.max(1, Math.min(size, 100));
        int p = Math.max(0, page);
        long total = store.count(status == null ? null : status.name(), type == null ? null : type.name());
        List<OutboxStore.Row> rows = store.list(status == null ? null : status.name(), type == null ? null : type.name(), s, p * s);
        return new PageResponse<>(rows, p, s, total, (int) Math.ceil(total / (double) s));
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        var snap = metrics.snapshot();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("counts", snap.counts());
        out.put("oldestWaitingSeconds", snap.oldestWaitingSeconds());
        out.put("asOf", Instant.now(clock));
        return out;
    }

    @PostMapping("/{id}/replay")
    public Map<String, Object> replay(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        service.replay(me.id(), id);
        return Map.of("id", id, "status", OutboxStatus.PENDING);
    }

    /** Replays up to 100 dead-lettered events (optionally of one type), oldest first. */
    @PostMapping("/replay-dead-letters")
    public Map<String, Object> replayAll(@AuthenticationPrincipal AuthenticatedUser me, @RequestParam(required = false) OutboxEventType type) {
        int n = 0;
        for (OutboxStore.Row r : store.list(OutboxStatus.DEAD_LETTER.name(), type == null ? null : type.name(), 100, 0)) {
            try {
                service.replay(me.id(), r.id());
                n++;
            } catch (ApiException ignored) {
                // changed state concurrently: skip
            }
        }
        return Map.of("replayed", n);
    }
}
