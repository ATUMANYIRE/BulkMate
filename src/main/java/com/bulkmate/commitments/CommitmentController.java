package com.bulkmate.commitments;

import com.bulkmate.commitments.CommitmentDtos.*;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.identity.AuthenticatedUser;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/commitments")
@RequiredArgsConstructor
public class CommitmentController {
    private final CommitmentService service;

    @GetMapping
    public PageResponse<CommitmentDto> mine(@AuthenticationPrincipal AuthenticatedUser me, Pageable p) {
        return service.mine(me.id(), SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    @GetMapping("/{id}")
    public CommitmentDto get(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return service.get(me, id);
    }

    @PatchMapping("/{id}")
    public CommitmentDto update(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody UpdateRequest r,
                                @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return service.update(me, id, r, key);
    }

    @DeleteMapping("/{id}")
    public CommitmentDto cancel(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return service.cancel(me, id);
    }
}
