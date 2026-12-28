package com.bulkmate.groups;

import com.bulkmate.catalog.CatalogQueryService;
import com.bulkmate.catalog.CatalogRepositories.*;
import com.bulkmate.catalog.Product;
import com.bulkmate.catalog.ProductListing;
import com.bulkmate.catalog.ProductVariant;
import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.domain.Money;
import com.bulkmate.common.events.DomainEvents;
import com.bulkmate.common.settings.PlatformSettingsService;
import com.bulkmate.groups.GroupDtos.*;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.identity.Role;
import com.bulkmate.identity.UserRepository;
import com.bulkmate.pricing.PriceTier;
import com.bulkmate.pricing.PricingRepositories.PriceTierRepository;
import com.bulkmate.pricing.PricingService;
import com.bulkmate.suppliers.SupplierDtos.TierRequest;
import jakarta.persistence.criteria.Predicate;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class GroupService {
    static final Map<String, String> SORTS = Map.of("createdAt", "createdAt", "deadline", "deadline", "title", "title",
            "committedQuantity", "committedQuantity", "targetQuantity", "targetQuantity");

    private final BuyingGroupRepository groups;
    private final PriceTierRepository tiers;
    private final ProductRepository products;
    private final ProductVariantRepository variants;
    private final ProductListingRepository listings;
    private final CommitmentRepository commitments;
    private final UserRepository users;
    private final CatalogQueryService catalog;
    private final GroupPricingService groupPricing;
    private final PricingService pricing;
    private final PlatformSettingsService settings;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final BulkMateProperties props;
    private final Clock clock;

    // ---- create / update ------------------------------------------------------------------------------------------------

    @Transactional
    public GroupDto create(AuthenticatedUser me, CreateGroupRequest r) {
        requireVerified(me);
        ProductVariant variant = catalog.canonicalVariant(r.variantId());
        ProductListing listing = pickListing(variant, r.listingId());
        String currency = (r.currency() != null ? r.currency() : listing.getCurrency());
        if (currency == null) throw ApiException.badRequest("CURRENCY_REQUIRED", "The listing has no currency; specify one");
        currency = currency.toUpperCase();
        Money.currency(currency);
        if (!props.pricing().supportedCurrencies().contains(currency)) {
            throw ApiException.badRequest("UNSUPPORTED_CURRENCY", "Currency " + currency + " is not supported. Supported: " + props.pricing().supportedCurrencies());
        }
        int minParticipants = r.minParticipants() == null ? 1 : r.minParticipants();
        if (r.maxQuantity() != null && r.maxQuantity() < r.targetQuantity()) throw ApiException.badRequest("INVALID_MAX_QUANTITY", "maxQuantity cannot be below targetQuantity");
        Instant now = Instant.now(clock);
        Instant latest = now.plus(Duration.ofDays(settings.integer("groups.max_duration_days", 90)));
        if (!r.deadline().isAfter(now.plus(Duration.ofMinutes(1))) || r.deadline().isAfter(latest)) {
            throw ApiException.badRequest("INVALID_DEADLINE", "deadline must be in the future and within " + settings.integer("groups.max_duration_days", 90) + " days");
        }
        if (r.fulfillmentType() == BuyingGroup.FulfillmentType.PICKUP && (r.pickupLocation() == null || r.pickupLocation().isBlank())) {
            throw ApiException.badRequest("PICKUP_LOCATION_REQUIRED", "pickupLocation is required for PICKUP groups");
        }
        pricing.validateTiers(r.tiers().stream().map(TierRequest::input).toList(), currency);

        BuyingGroup g = new BuyingGroup();
        g.setTitle(r.title().trim());
        g.setDescription(r.description());
        g.setVariantId(variant.getId());
        g.setListingId(listing.getId());
        g.setOrganizerId(me.id());
        g.setTargetQuantity(r.targetQuantity());
        g.setMinParticipants(minParticipants);
        g.setMaxQuantity(r.maxQuantity());
        g.setMaxQuantityPerUser(r.maxQuantityPerUser());
        g.setUnitLabel(r.unitLabel() == null || r.unitLabel().isBlank() ? "unit" : r.unitLabel().trim());
        g.setCurrency(currency);
        // The retail reference is only comparable when the store's currency is the group's; it is an advertised, unverified price.
        g.setRetailUnitPrice(currency.equals(listing.getCurrency()) ? listing.getAdvertisedPrice() : null);
        g.setLockPolicy(r.lockPolicy() == null ? BuyingGroup.LockPolicy.ON_TARGET : r.lockPolicy());
        g.setStartsAt(now);
        g.setDeadline(r.deadline());
        g.setPaymentWindowHours(r.paymentWindowHours() == null ? settings.integer("groups.default_payment_window_hours", 48) : r.paymentWindowHours());
        g.setFulfillmentType(r.fulfillmentType());
        g.setPickupLocation(r.pickupLocation());
        g.setDeliveryRegion(r.deliveryRegion());
        g.setCountryCode(r.countryCode() == null ? null : r.countryCode().toUpperCase());
        g.setSharedCostTotal(r.sharedCostTotal() == null ? Money.round(BigDecimal.ZERO, currency) : Money.round(r.sharedCostTotal(), currency));
        if (Boolean.TRUE.equals(r.publish())) g.moveTo(GroupStatus.OPEN);
        groups.save(g);
        saveTiers(g, r.tiers());
        users.findById(me.id()).ifPresent(u -> u.getRoles().add(Role.GROUP_ORGANIZER));
        audit.record(me.id(), "GROUP_CREATED", "BuyingGroup", g.getId(), Map.of("status", g.getStatus().name()));
        if (g.getStatus() == GroupStatus.OPEN) events.publishEvent(new DomainEvents.GroupCreated(g.getId(), me.id()));
        return dto(g, me);
    }

    @Transactional
    public GroupDto update(AuthenticatedUser me, UUID id, UpdateGroupRequest r) {
        BuyingGroup g = groups.lockById(id).orElseThrow(() -> ApiException.notFound("Group"));
        requireManager(me, g);
        if (g.getStatus().isTerminal() || g.getStatus().ordinal() > GroupStatus.TARGET_REACHED.ordinal()) {
            throw ApiException.conflict("GROUP_LOCKED", "A group in " + g.getStatus() + " can no longer be edited");
        }
        if (r.title() != null && !r.title().isBlank()) g.setTitle(r.title().trim());
        if (r.description() != null) g.setDescription(r.description());
        if (r.deadline() != null) {
            Instant now = Instant.now(clock);
            Instant latest = g.getStartsAt().plus(Duration.ofDays(settings.integer("groups.max_duration_days", 90)));
            if (r.deadline().isBefore(g.getDeadline())) throw ApiException.badRequest("INVALID_DEADLINE", "A deadline can only be extended, never shortened");
            if (r.deadline().isAfter(latest) || !r.deadline().isAfter(now)) throw ApiException.badRequest("INVALID_DEADLINE", "deadline exceeds the maximum group duration");
            g.setDeadline(r.deadline());
        }
        if (r.tiers() != null) {
            if (g.getStatus() != GroupStatus.DRAFT) throw ApiException.conflict("TIERS_LOCKED", "Price tiers can only be changed while the group is a draft");
            pricing.validateTiers(r.tiers().stream().map(TierRequest::input).toList(), g.getCurrency());
            tiers.deleteByGroupId(g.getId());
            saveTiers(g, r.tiers());
        }
        audit.record(me.id(), "GROUP_UPDATED", "BuyingGroup", g.getId(), Map.of());
        return dto(g, me);
    }

    // ---- queries --------------------------------------------------------------------------------------------------------

    public record Filter(String q, List<GroupStatus> statuses, UUID productId, UUID variantId, UUID categoryId, BuyingGroup.FulfillmentType fulfillmentType,
                         String currency, String country, UUID organizerId, Instant endingBefore, Boolean mine) {}

    @Transactional(readOnly = true)
    public PageResponse<GroupDto> search(AuthenticatedUser me, Filter f, Pageable pageable) {
        Pageable p = SortGuard.apply(pageable, SORTS, Sort.by(Sort.Direction.DESC, "createdAt"));
        var page = groups.findAll(spec(me, f), p);
        Ctx ctx = ctx(page.getContent());        // everything the page needs is loaded in a fixed number of queries
        return PageResponse.of(page, g -> dto(g, me, ctx));
    }

    @Transactional(readOnly = true)
    public GroupDto get(AuthenticatedUser me, UUID id) {
        return dto(visible(me, id), me);
    }

    /** Aggregate numbers only (no people): safe to broadcast to anyone watching the group. Empty for drafts. */
    @Transactional(readOnly = true)
    public ProgressDto publicProgress(UUID id) {
        BuyingGroup g = groups.findById(id).orElseThrow(() -> ApiException.notFound("Group"));
        return g.getStatus() == GroupStatus.DRAFT ? null : progressOf(g);
    }

    @Transactional(readOnly = true)
    public ProgressDto progress(AuthenticatedUser me, UUID id) {
        return progressOf(visible(me, id));
    }

    private ProgressDto progressOf(BuyingGroup g) {
        var ts = groupPricing.activeTiers(g);
        PricingService.NextTier nt = PricingService.nextTier(ts, Math.max(1, g.getCommittedQuantity()));
        long secs = Math.max(0, Duration.between(Instant.now(clock), g.getDeadline()).getSeconds());
        return new ProgressDto(g.getId(), g.getStatus(), g.getCommittedQuantity(), g.getTargetQuantity(), g.getParticipantCount(), g.getMinParticipants(),
                percent(g), Math.max(0, g.getTargetQuantity() - g.getCommittedQuantity()), g.targetMet(), groupPricing.currentUnitPrice(g),
                nt == null ? null : new NextTierView(nt.minQuantity(), nt.unitPrice(), nt.unitsToUnlock(), nt.savingPerUnit()), g.getStatus().acceptsCommitments() ? secs : 0);
    }

    @Transactional(readOnly = true)
    public List<TierView> priceTiers(AuthenticatedUser me, UUID id) {
        return tierViews(visible(me, id));
    }

    /** Names are shown only to the people running the group; everyone else just sees the counts on the group. */
    @Transactional(readOnly = true)
    public List<ParticipantDto> participants(AuthenticatedUser me, UUID id) {
        BuyingGroup g = visible(me, id);
        requireManager(me, g);
        List<Commitment> cs = commitments.findByGroupIdOrderByCreatedAtAscIdAsc(id).stream().filter(c -> c.getStatus().isLive()).toList();
        Map<UUID, String> names = new java.util.HashMap<>();
        if (!cs.isEmpty()) users.names(cs.stream().map(Commitment::getUserId).distinct().toList()).forEach(u -> names.put(u.getId(), u.getDisplayName()));
        return cs.stream().map(c -> new ParticipantDto(c.getUserId(), names.get(c.getUserId()), c.getQuantity(), c.getStatus().name())).toList();
    }

    public BuyingGroup visible(AuthenticatedUser me, UUID id) {
        BuyingGroup g = groups.findById(id).orElseThrow(() -> ApiException.notFound("Group"));
        if (g.getStatus() == GroupStatus.DRAFT && (me == null || (!g.getOrganizerId().equals(me.id()) && !me.isAdmin()))) throw ApiException.notFound("Group");
        return g;
    }

    public void requireManager(AuthenticatedUser me, BuyingGroup g) {
        if (!g.getOrganizerId().equals(me.id()) && !me.isAdmin()) {
            if (g.getStatus() == GroupStatus.DRAFT) throw ApiException.notFound("Group");
            throw ApiException.forbidden("Only the organizer or an administrator can do this");
        }
    }

    public void requireVerified(AuthenticatedUser me) {
        if (props.security().requireEmailVerification() && !me.emailVerified()) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "EMAIL_NOT_VERIFIED", "Verify your email address before creating or joining groups");
        }
    }

    // ---- mapping --------------------------------------------------------------------------------------------------------

    /** Everything {@link #dto} reads besides the group itself, loaded once for a whole page so a list does not issue queries per row. */
    private record Ctx(Map<UUID, ProductVariant> variants, Map<UUID, Product> products, Map<UUID, ProductListing> listings, Map<UUID, String> organizers,
                       Map<UUID, List<PriceTier>> tiers, Map<UUID, BigDecimal> shared, BigDecimal feePercent, BigDecimal feeFixed, boolean requireQuote) {}

    private Ctx ctx(java.util.Collection<BuyingGroup> gs) {
        Map<UUID, ProductVariant> vs = new java.util.HashMap<>();
        Map<UUID, Product> ps = new java.util.HashMap<>();
        Map<UUID, ProductListing> ls = new java.util.HashMap<>();
        Map<UUID, String> orgs = new java.util.HashMap<>();
        if (!gs.isEmpty()) {
            variants.findAllById(gs.stream().map(BuyingGroup::getVariantId).distinct().toList()).forEach(v -> vs.put(v.getId(), v));
            products.findAllById(vs.values().stream().map(ProductVariant::getProductId).distinct().toList()).forEach(x -> ps.put(x.getId(), x));
            listings.findAllById(gs.stream().map(BuyingGroup::getListingId).distinct().toList()).forEach(l -> ls.put(l.getId(), l));
            users.names(gs.stream().map(BuyingGroup::getOrganizerId).distinct().toList()).forEach(u -> orgs.put(u.getId(), u.getDisplayName()));
        }
        return new Ctx(vs, ps, ls, orgs, groupPricing.activeTiers(gs), groupPricing.sharedCosts(gs), pricing.feePercent(), pricing.feeFixed(),
                settings.bool("pricing.require_supplier_quote", false));
    }

    public GroupDto dto(BuyingGroup g, AuthenticatedUser viewer) {
        return dto(g, viewer, ctx(List.of(g)));
    }

    private GroupDto dto(BuyingGroup g, AuthenticatedUser viewer, Ctx c) {
        ProductVariant v = java.util.Objects.requireNonNull(c.variants().get(g.getVariantId()), "variant");
        Product p = java.util.Objects.requireNonNull(c.products().get(v.getProductId()), "product");
        ProductListing l = java.util.Objects.requireNonNull(c.listings().get(g.getListingId()), "listing");
        var organizer = new OrganizerView(g.getOrganizerId(), java.util.Objects.requireNonNull(c.organizers().get(g.getOrganizerId()), "organizer"));
        var ts = c.tiers().get(g.getId());
        int q = Math.max(1, g.getCommittedQuantity());
        BigDecimal current = PricingService.unitPriceFor(ts, q);
        PricingService.NextTier nt = PricingService.nextTier(ts, q);
        BigDecimal perUnit = g.getRetailUnitPrice() == null ? null : PricingService.savings(g.getRetailUnitPrice(), current, 1, g.getCurrency());
        BigDecimal soFar = g.getRetailUnitPrice() == null ? null : PricingService.savings(g.getRetailUnitPrice(), current, g.getCommittedQuantity(), g.getCurrency());
        boolean needsQuote = g.getAcceptedQuoteId() == null && c.requireQuote();
        return new GroupDto(g.getId(), g.getTitle(), g.getDescription(), g.getStatus(), p.getId(), p.getName(), p.getBrand(), v.getId(), v.getName(), l.getId(),
                l.getStoreHost(), l.getCanonicalUrl(), organizer,
                g.getTargetQuantity(), g.getCommittedQuantity(), g.getParticipantCount(), g.getMinParticipants(), g.getMaxQuantity(), g.getMaxQuantityPerUser(),
                percent(g), Math.max(0, g.getTargetQuantity() - g.getCommittedQuantity()), g.getUnitLabel(), g.getCurrency(),
                g.getRetailUnitPrice(), g.getRetailUnitPrice() == null ? null : "ADVERTISED_UNVERIFIED", groupPricing.quoted(g) ? "SUPPLIER_QUOTED" : "ESTIMATED",
                tierViews(ts, g), current, nt == null ? null : new NextTierView(nt.minQuantity(), nt.unitPrice(), nt.unitsToUnlock(), nt.savingPerUnit()),
                perUnit, soFar, c.shared().get(g.getId()), c.feePercent(), c.feeFixed(), needsQuote, g.getAcceptedQuoteId(),
                g.getLockPolicy(), g.getStartsAt(), g.getDeadline(), g.getPaymentDeadline(), g.getPaymentWindowHours(), g.getFulfillmentType(),
                g.getPickupLocation(), g.getDeliveryRegion(), g.getCountryCode(), g.getFinalUnitPrice(), g.getFinalTotal(), g.getEstimatedSavings(),
                g.getQuotedSavings(), g.getVerifiedSavings(), g.getFailureReason(), g.getCreatedAt(), g.getLockedAt(), g.getFundedAt(), g.getCompletedAt());
    }

    private List<TierView> tierViews(BuyingGroup g) {
        return tierViews(groupPricing.activeTiers(g), g);
    }

    private List<TierView> tierViews(List<PriceTier> ts, BuyingGroup g) {
        BigDecimal current = PricingService.unitPriceFor(ts, Math.max(1, g.getCommittedQuantity()));
        int q = Math.max(1, g.getCommittedQuantity());
        int currentMin = ts.stream().filter(t -> t.getMinQuantity() <= q).mapToInt(PriceTier::getMinQuantity).max().orElse(1);
        return ts.stream().map(t -> new TierView(t.getMinQuantity(), t.getUnitPrice(), t.getSource().name(), t.getMinQuantity() == currentMin && t.getUnitPrice().compareTo(current) == 0)).toList();
    }

    private static int percent(BuyingGroup g) {
        return (int) Math.min(100, (100L * g.getCommittedQuantity()) / Math.max(1, g.getTargetQuantity()));
    }

    private void saveTiers(BuyingGroup g, List<TierRequest> in) {
        for (TierRequest t : in) {
            PriceTier pt = new PriceTier();
            pt.setGroupId(g.getId());
            pt.setMinQuantity(t.minQuantity());
            pt.setUnitPrice(Money.unitPrice(t.unitPrice()));
            pt.setSource(PriceTier.Source.ESTIMATED);
            tiers.save(pt);
        }
    }

    private ProductListing pickListing(ProductVariant root, UUID listingId) {
        List<UUID> family = new ArrayList<>(List.of(root.getId()));
        variants.findByCanonicalVariantId(root.getId()).forEach(v -> family.add(v.getId()));
        if (listingId != null) {
            ProductListing l = listings.findById(listingId).orElseThrow(() -> ApiException.notFound("Listing"));
            if (!family.contains(l.getVariantId())) throw ApiException.unprocessable("LISTING_VARIANT_MISMATCH", "That listing is for a different product variant");
            return l;
        }
        return listings.findByVariantIdIn(family).stream().max(java.util.Comparator.comparing(ProductListing::getExtractedAt, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())))
                .orElseThrow(() -> ApiException.unprocessable("NO_LISTING", "This variant has no store listing to reference; submit a product URL first"));
    }

    private Specification<BuyingGroup> spec(AuthenticatedUser me, Filter f) {
        return (root, query, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            // drafts are private to their organizer (and admins)
            Predicate notDraft = cb.notEqual(root.get("status"), GroupStatus.DRAFT);
            if (me == null) ps.add(notDraft);
            else if (!me.isAdmin()) ps.add(cb.or(notDraft, cb.equal(root.get("organizerId"), me.id())));
            if (f.q() != null && !f.q().isBlank()) {
                String like = "%" + f.q().trim().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                ps.add(cb.like(cb.lower(root.get("title")), like, '\\'));
            }
            if (f.statuses() != null && !f.statuses().isEmpty()) ps.add(root.get("status").in(f.statuses()));
            if (f.variantId() != null) ps.add(cb.equal(root.get("variantId"), f.variantId()));
            if (f.productId() != null) {
                var sq = query.subquery(UUID.class);
                var v = sq.from(ProductVariant.class);
                sq.select(v.get("id")).where(cb.equal(v.get("productId"), f.productId()));
                ps.add(root.get("variantId").in(sq));
            }
            if (f.categoryId() != null) {
                var sq = query.subquery(UUID.class);
                var v = sq.from(ProductVariant.class);
                var pr = sq.from(Product.class);
                sq.select(v.get("id")).where(cb.equal(v.get("productId"), pr.get("id")), cb.equal(pr.get("categoryId"), f.categoryId()));
                ps.add(root.get("variantId").in(sq));
            }
            if (f.fulfillmentType() != null) ps.add(cb.equal(root.get("fulfillmentType"), f.fulfillmentType()));
            if (f.currency() != null) ps.add(cb.equal(root.get("currency"), f.currency().toUpperCase()));
            if (f.country() != null) ps.add(cb.equal(root.get("countryCode"), f.country().toUpperCase()));
            if (f.organizerId() != null) ps.add(cb.equal(root.get("organizerId"), f.organizerId()));
            if (f.endingBefore() != null) ps.add(cb.lessThanOrEqualTo(root.get("deadline"), f.endingBefore()));
            if (Boolean.TRUE.equals(f.mine()) && me != null) {
                var sq = query.subquery(UUID.class);
                var c = sq.from(Commitment.class);
                sq.select(c.get("groupId")).where(cb.equal(c.get("userId"), me.id()), c.get("status").in(java.util.Arrays.stream(Commitment.Status.values()).filter(Commitment.Status::isLive).toList()));
                ps.add(cb.or(root.get("id").in(sq), cb.equal(root.get("organizerId"), me.id())));
            }
            return cb.and(ps.toArray(new Predicate[0]));
        };
    }
}
