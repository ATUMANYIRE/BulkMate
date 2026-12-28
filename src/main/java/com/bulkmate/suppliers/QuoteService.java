package com.bulkmate.suppliers;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.Money;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.pricing.PriceTier;
import com.bulkmate.pricing.PricingRepositories.PriceTierRepository;
import com.bulkmate.pricing.PricingRepositories.SupplierQuoteRepository;
import com.bulkmate.pricing.PricingService;
import com.bulkmate.pricing.SupplierQuote;
import com.bulkmate.suppliers.SupplierDtos.*;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Supplier price offers. A quote is a SUPPLIER-QUOTED price; it is never the retailer's advertised price. */
@Service
@RequiredArgsConstructor
public class QuoteService {
    private final SupplierQuoteRepository quotes;
    private final PriceTierRepository tiers;
    private final BuyingGroupRepository groups;
    private final SupplierRepository suppliers;
    private final SupplierService supplierService;
    private final PricingService pricing;
    private final com.bulkmate.groups.GroupService groupService;
    private final SupplierRepositories.SupplierListingRepository listings;
    private final com.bulkmate.outbox.OutboxService outbox;
    private final Clock clock;

    public record QuoteRequestResult(int requested, int alreadyRequested) {}

    /** Organizer/admin asks suppliers who list this variant (or a chosen subset of them) to quote. Delivery happens from the outbox. */
    @Transactional
    public QuoteRequestResult requestQuotes(AuthenticatedUser me, UUID groupId, List<UUID> only) {
        BuyingGroup g = groups.findById(groupId).orElseThrow(() -> ApiException.notFound("Group"));
        groupService.requireManager(me, g);
        if (!g.getStatus().acceptsCommitments()) throw ApiException.conflict("GROUP_NOT_ACCEPTING_QUOTES", "Quotes can only be requested while a group is open");
        int sent = 0, dup = 0;
        for (UUID sid : listings.activeSupplierIdsForVariant(g.getVariantId())) {
            if (only != null && !only.isEmpty() && !only.contains(sid)) continue;
            if (suppliers.findById(sid).filter(s -> s.getStatus() == Supplier.Status.ACTIVE).isEmpty()) continue;
            boolean added = outbox.enqueue(com.bulkmate.outbox.OutboxEventType.SUPPLIER_QUOTE_REQUEST, "BuyingGroup", groupId,
                    new com.bulkmate.outbox.OutboxPayloads.SupplierQuoteRequest(groupId, sid, me.id()), "qreq:" + groupId + ":" + sid);
            if (added) sent++; else dup++;
        }
        return new QuoteRequestResult(sent, dup);
    }

    @Transactional
    public QuoteDto submit(AuthenticatedUser me, UUID groupId, QuoteRequest r) {
        Supplier supplier = supplierService.activeForUser(me.id());
        BuyingGroup g = groups.findById(groupId).orElseThrow(() -> ApiException.notFound("Group"));
        if (!g.getStatus().acceptsCommitments()) throw ApiException.conflict("GROUP_NOT_ACCEPTING_QUOTES", "Quotes can only be submitted while a group is open");
        if (!supplierService.canSource(supplier.getId(), g.getVariantId())) {
            throw ApiException.conflict("SUPPLIER_LISTING_REQUIRED", "Add this product variant to your supplier listings before quoting on it");
        }
        Instant now = Instant.now(clock);
        if (!r.validUntil().isAfter(now) || r.validUntil().isAfter(now.plus(Duration.ofDays(365)))) {
            throw ApiException.badRequest("INVALID_VALID_UNTIL", "validUntil must be in the future and within one year");
        }
        pricing.validateTiers(r.tiers().stream().map(SupplierDtos.TierRequest::input).toList(), g.getCurrency());
        BigDecimal shared = r.sharedCost() == null ? BigDecimal.ZERO : Money.round(r.sharedCost(), g.getCurrency());
        // a newer offer from the same supplier replaces its previous open one
        for (SupplierQuote old : quotes.findByGroupIdOrderByCreatedAtDesc(groupId)) {
            if (old.getSupplierId().equals(supplier.getId()) && old.getStatus() == SupplierQuote.Status.SUBMITTED) old.setStatus(SupplierQuote.Status.WITHDRAWN);
        }
        SupplierQuote q = new SupplierQuote();
        q.setSupplierId(supplier.getId());
        q.setVariantId(g.getVariantId());
        q.setGroupId(groupId);
        q.setCurrency(g.getCurrency());
        q.setMinOrderQuantity(r.minOrderQuantity() == null ? 1 : r.minOrderQuantity());
        q.setSharedCost(shared);
        q.setLeadTimeDays(r.leadTimeDays());
        q.setValidUntil(r.validUntil());
        q.setNotes(r.notes());
        quotes.save(q);
        for (SupplierDtos.TierRequest t : r.tiers()) {
            PriceTier pt = new PriceTier();
            pt.setQuoteId(q.getId());
            pt.setMinQuantity(t.minQuantity());
            pt.setUnitPrice(Money.unitPrice(t.unitPrice()));
            pt.setSource(PriceTier.Source.SUPPLIER_QUOTED);
            tiers.save(pt);
        }
        return dto(q, supplier.getBusinessName());
    }

    @Transactional
    public QuoteDto withdraw(AuthenticatedUser me, UUID quoteId) {
        Supplier supplier = supplierService.forUser(me.id());
        SupplierQuote q = quotes.findById(quoteId).filter(x -> x.getSupplierId().equals(supplier.getId())).orElseThrow(() -> ApiException.notFound("Quote"));
        if (q.getStatus() != SupplierQuote.Status.SUBMITTED) throw ApiException.conflict("QUOTE_NOT_WITHDRAWABLE", "Only an open quote can be withdrawn (status " + q.getStatus() + ")");
        q.setStatus(SupplierQuote.Status.WITHDRAWN);
        return dto(q, supplier.getBusinessName());
    }

    @Transactional(readOnly = true)
    public List<QuoteDto> mine(UUID userId) {
        Supplier s = supplierService.forUser(userId);
        return dtos(quotes.findBySupplierIdOrderByCreatedAtDesc(s.getId()), Map.of(s.getId(), s.getBusinessName()));
    }

    /** Organizer/admin view. Supplier identities are only revealed to those who decide on the quotes. */
    @Transactional(readOnly = true)
    public List<QuoteDto> forGroup(AuthenticatedUser me, UUID groupId) {
        BuyingGroup g = groups.findById(groupId).orElseThrow(() -> ApiException.notFound("Group"));
        if (!g.getOrganizerId().equals(me.id()) && !me.isAdmin()) throw ApiException.notFound("Group");
        List<SupplierQuote> qs = quotes.findByGroupIdOrderByCreatedAtDesc(groupId);
        Map<UUID, String> names = suppliers.findAllById(qs.stream().map(SupplierQuote::getSupplierId).distinct().toList()).stream()
                .collect(Collectors.toMap(Supplier::getId, Supplier::getBusinessName));
        return dtos(qs, names);
    }

    public List<PriceTier> tiersOf(UUID quoteId) {
        return tiers.findByQuoteIdOrderByMinQuantityAsc(quoteId);
    }

    /** Quotes with their tiers: one query for all the tiers, not one per quote. */
    private List<QuoteDto> dtos(List<SupplierQuote> qs, Map<UUID, String> supplierNames) {
        if (qs.isEmpty()) return List.of();
        Map<UUID, List<PriceTier>> byQuote = tiers.findByQuoteIdInOrderByMinQuantityAsc(qs.stream().map(SupplierQuote::getId).toList()).stream().collect(Collectors.groupingBy(PriceTier::getQuoteId));
        return qs.stream().map(q -> dto(q, supplierNames.get(q.getSupplierId()), byQuote.getOrDefault(q.getId(), List.of()))).toList();
    }

    public QuoteDto dto(SupplierQuote q, String supplierName) {
        return dto(q, supplierName, tiers.findByQuoteIdOrderByMinQuantityAsc(q.getId()));
    }

    private QuoteDto dto(SupplierQuote q, String supplierName, List<PriceTier> tierRows) {
        List<TierDto> ts = tierRows.stream().map(t -> new TierDto(t.getMinQuantity(), t.getUnitPrice())).toList();
        return new QuoteDto(q.getId(), q.getGroupId(), q.getSupplierId(), supplierName, q.getVariantId(), q.getCurrency(), q.getMinOrderQuantity(),
                q.getSharedCost(), q.getLeadTimeDays(), q.getValidUntil(), q.getStatus().name(), q.getNotes(), ts, "SUPPLIER_QUOTED");
    }
}
