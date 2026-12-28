package com.bulkmate.notifications;

import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.notifications.NotificationService.NotificationDto;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {
    private final NotificationService service;

    @GetMapping
    public PageResponse<NotificationDto> list(@AuthenticationPrincipal AuthenticatedUser me, @RequestParam(defaultValue = "false") boolean unread, Pageable p) {
        return service.mine(me.id(), unread, SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    @GetMapping("/unread-count")
    public Map<String, Long> unread(@AuthenticationPrincipal AuthenticatedUser me) {
        return Map.of("unread", service.unread(me.id()));
    }

    @PostMapping("/{id}/read")
    public NotificationDto read(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return service.markRead(me.id(), id);
    }

    @PostMapping("/read-all")
    public Map<String, Integer> readAll(@AuthenticationPrincipal AuthenticatedUser me) {
        return Map.of("updated", service.markAllRead(me.id()));
    }
}
