package com.bulkmate.groups;

import com.bulkmate.commitments.CommitmentDtos.*;
import com.bulkmate.commitments.CommitmentService;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.groups.GroupDtos.*;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.suppliers.QuoteService;
import com.bulkmate.suppliers.SupplierDtos.QuoteDto;
import com.bulkmate.suppliers.SupplierDtos.QuoteRequest;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/groups")
@RequiredArgsConstructor
public class GroupController {
    private final GroupService groups;
    private final GroupLifecycleService lifecycle;
    private final CommitmentService commitments;
    private final QuoteService quotes;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public GroupDto create(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody CreateGroupRequest r) {
        return groups.create(me, r);
    }

    @GetMapping
    public PageResponse<GroupDto> search(@AuthenticationPrincipal AuthenticatedUser me, @RequestParam(required = false) String q,
                                         @RequestParam(required = false) List<GroupStatus> status, @RequestParam(required = false) UUID productId,
                                         @RequestParam(required = false) UUID variantId, @RequestParam(required = false) UUID categoryId,
                                         @RequestParam(required = false) BuyingGroup.FulfillmentType fulfillmentType, @RequestParam(required = false) String currency,
                                         @RequestParam(required = false) String country, @RequestParam(required = false) UUID organizerId,
                                         @RequestParam(required = false) Instant endingBefore, @RequestParam(required = false) Boolean mine, Pageable pageable) {
        return groups.search(me, new GroupService.Filter(q, status, productId, variantId, categoryId, fulfillmentType, currency, country, organizerId, endingBefore, mine), pageable);
    }

    @GetMapping("/{id}")
    public GroupDto get(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return groups.get(me, id);
    }

    @PatchMapping("/{id}")
    public GroupDto update(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody UpdateGroupRequest r) {
        return groups.update(me, id, r);
    }

    @GetMapping("/{id}/progress")
    public ProgressDto progress(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return groups.progress(me, id);
    }

    @GetMapping("/{id}/price-tiers")
    public List<TierView> tiers(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return groups.priceTiers(me, id);
    }

    @GetMapping("/{id}/participants")
    public List<ParticipantDto> participants(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return groups.participants(me, id);
    }

    @PostMapping("/{id}/publish")
    public GroupDto publish(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return lifecycle.publish(me, id);
    }

    @PostMapping("/{id}/lock")
    public GroupDto lock(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return lifecycle.lockNow(me, id);
    }

    @PostMapping("/{id}/cancel")
    public GroupDto cancel(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody(required = false) CancelRequest r) {
        return lifecycle.cancel(me, id, r == null ? null : r.reason());
    }

    // ---- commitments ----------------------------------------------------------------------------------------------------

    @PostMapping("/{id}/commitments")
    @ResponseStatus(HttpStatus.CREATED)
    public CommitmentDto join(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody JoinRequest r,
                              @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return commitments.join(me, id, r, key);
    }

    // ---- supplier quotes ------------------------------------------------------------------------------------------------

    @PostMapping("/{id}/quotes")
    @ResponseStatus(HttpStatus.CREATED)
    public QuoteDto submitQuote(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody QuoteRequest r) {
        return quotes.submit(me, id, r);
    }

    @GetMapping("/{id}/quotes")
    public List<QuoteDto> listQuotes(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return quotes.forGroup(me, id);
    }

    @PostMapping("/{id}/quotes/{quoteId}/accept")
    public GroupDto acceptQuote(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @PathVariable UUID quoteId) {
        return lifecycle.acceptQuote(me, id, quoteId);
    }
}
