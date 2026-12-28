package com.bulkmate.groups;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.identity.AuthenticatedUser;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** A participant's answers to a re-pricing proposal (policy SHRINK_IF_REPRICED). Nothing changes for them unless they accept. */
@RestController
@RequestMapping("/api/v1/commitments/{id}/repricing")
@RequiredArgsConstructor
public class RecoveryController {
    private final GroupLifecycleService lifecycle;
    private final GroupRecoveryService recovery;
    private final com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository commitments;
    private final GroupRepositories.BuyingGroupRepository groups;

    public record ProposalDto(UUID commitmentId, UUID groupId, java.math.BigDecimal currentTotal, java.math.BigDecimal proposedTotal, java.math.BigDecimal proposedUnitPrice,
                              String currency, String status, Instant respondBy) {}

    @GetMapping
    public ProposalDto get(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        var c = commitments.findById(id).filter(x -> x.getUserId().equals(me.id())).orElseThrow(() -> ApiException.notFound("Commitment"));
        var g = groups.findById(c.getGroupId()).orElseThrow();
        return recovery.proposalFor(id, g.getRecoveryDeadline()).map(p -> new ProposalDto(p.commitmentId(), p.groupId(), p.oldTotal(), p.newTotal(), p.newUnitPrice(), p.currency(), p.status(), p.respondBy()))
                .orElseThrow(() -> ApiException.notFound("Repricing proposal"));
    }

    @PostMapping("/accept")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void accept(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        lifecycle.respondToRepricing(me.id(), id, true);
    }

    @PostMapping("/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decline(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        lifecycle.respondToRepricing(me.id(), id, false);
    }
}
