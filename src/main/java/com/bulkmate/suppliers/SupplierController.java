package com.bulkmate.suppliers;

import com.bulkmate.common.api.PageResponse;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.suppliers.SupplierDtos.*;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class SupplierController {
    private final SupplierService suppliers;
    private final QuoteService quotes;
    private final ProcurementService procurement;

    @PostMapping("/suppliers/register")
    @ResponseStatus(HttpStatus.CREATED)
    public SupplierDto register(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody SupplierRequest r) {
        return suppliers.register(me, r);
    }

    @GetMapping("/suppliers/me")
    public SupplierDto me(@AuthenticationPrincipal AuthenticatedUser me) {
        return suppliers.mine(me.id());
    }

    @PutMapping("/suppliers/me")
    public SupplierDto update(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody SupplierRequest r) {
        return suppliers.update(me.id(), r);
    }

    @GetMapping("/suppliers/me/listings")
    public List<ListingDto> listings(@AuthenticationPrincipal AuthenticatedUser me) {
        return suppliers.listings(me.id());
    }

    @PostMapping("/suppliers/me/listings")
    @ResponseStatus(HttpStatus.CREATED)
    public ListingDto addListing(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody ListingRequest r) {
        return suppliers.addListing(me.id(), r);
    }

    @DeleteMapping("/suppliers/me/listings/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeListing(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        suppliers.removeListing(me.id(), id);
    }

    @GetMapping("/suppliers/me/quotes")
    public List<QuoteDto> myQuotes(@AuthenticationPrincipal AuthenticatedUser me) {
        return quotes.mine(me.id());
    }

    public record QuoteRequestBody(List<UUID> supplierIds) {}

    @PostMapping("/groups/{id}/quote-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public QuoteService.QuoteRequestResult requestQuotes(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id,
                                                         @RequestBody(required = false) QuoteRequestBody body) {
        return quotes.requestQuotes(me, id, body == null ? null : body.supplierIds());
    }

    @PostMapping("/suppliers/me/quotes/{id}/withdraw")
    public QuoteDto withdraw(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return quotes.withdraw(me, id);
    }

    @GetMapping("/suppliers/me/purchase-orders")
    public PageResponse<PurchaseOrderDto> myOrders(@AuthenticationPrincipal AuthenticatedUser me, Pageable p) {
        return procurement.mine(me.id(), p);
    }

    @GetMapping("/suppliers/{id}")
    public PublicSupplierDto profile(@PathVariable UUID id) {
        return suppliers.publicProfile(id);
    }

    @GetMapping("/purchase-orders/{id}")
    public PurchaseOrderDto purchaseOrder(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return procurement.get(me, id);
    }

    @PostMapping("/purchase-orders/{id}/confirm")
    public PurchaseOrderDto confirm(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody ConfirmRequest r) {
        return procurement.confirm(me, id, r);
    }

    @PostMapping("/purchase-orders/{id}/reject")
    public PurchaseOrderDto reject(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody RejectRequest r) {
        return procurement.reject(me, id, r.reason());
    }
}
