package com.bulkmate.groups;

import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.domain.Money;
import com.bulkmate.pricing.PriceTier;
import com.bulkmate.pricing.PricingRepositories.PriceTierRepository;
import com.bulkmate.pricing.PricingService;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Which tiers/prices currently apply to a group: the accepted supplier quote if there is one, else the organizer's estimates. */
@Service
@RequiredArgsConstructor
public class GroupPricingService {
    private final PriceTierRepository tiers;
    private final com.bulkmate.pricing.PricingRepositories.SupplierQuoteRepository quotes;
    private final CommitmentRepository commitments;

    public List<PriceTier> activeTiers(BuyingGroup g) {
        return g.getAcceptedQuoteId() != null ? tiers.findByQuoteIdOrderByMinQuantityAsc(g.getAcceptedQuoteId()) : tiers.findByGroupIdOrderByMinQuantityAsc(g.getId());
    }

    /** activeTiers for a page of groups in at most two queries (list endpoints), keyed by group id. */
    public Map<UUID, List<PriceTier>> activeTiers(Collection<BuyingGroup> gs) {
        List<UUID> own = gs.stream().filter(g -> g.getAcceptedQuoteId() == null).map(BuyingGroup::getId).toList();
        List<UUID> quoted = gs.stream().map(BuyingGroup::getAcceptedQuoteId).filter(Objects::nonNull).distinct().toList();
        Map<UUID, List<PriceTier>> byGroup = own.isEmpty() ? Map.of() : tiers.findByGroupIdInOrderByMinQuantityAsc(own).stream().collect(Collectors.groupingBy(PriceTier::getGroupId));
        Map<UUID, List<PriceTier>> byQuote = quoted.isEmpty() ? Map.of() : tiers.findByQuoteIdInOrderByMinQuantityAsc(quoted).stream().collect(Collectors.groupingBy(PriceTier::getQuoteId));
        Map<UUID, List<PriceTier>> out = new HashMap<>();
        for (BuyingGroup g : gs) out.put(g.getId(), g.getAcceptedQuoteId() != null ? byQuote.getOrDefault(g.getAcceptedQuoteId(), List.of()) : byGroup.getOrDefault(g.getId(), List.of()));
        return out;
    }

    /** sharedCost for a page of groups in at most one query, keyed by group id. */
    public Map<UUID, BigDecimal> sharedCosts(Collection<BuyingGroup> gs) {
        List<UUID> quoted = gs.stream().map(BuyingGroup::getAcceptedQuoteId).filter(Objects::nonNull).distinct().toList();
        Map<UUID, BigDecimal> byQuote = new HashMap<>();
        if (!quoted.isEmpty()) quotes.findAllById(quoted).forEach(q -> byQuote.put(q.getId(), q.getSharedCost()));
        Map<UUID, BigDecimal> out = new HashMap<>();
        for (BuyingGroup g : gs) out.put(g.getId(), g.getAcceptedQuoteId() != null ? Objects.requireNonNull(byQuote.get(g.getAcceptedQuoteId())) : g.getSharedCostTotal());
        return out;
    }

    public boolean quoted(BuyingGroup g) {
        return g.getAcceptedQuoteId() != null;
    }

    public BigDecimal sharedCost(BuyingGroup g) {
        return g.getAcceptedQuoteId() != null ? quotes.findById(g.getAcceptedQuoteId()).orElseThrow().getSharedCost() : g.getSharedCostTotal();
    }

    /** Price per unit at the quantity committed so far (or at 1 unit while nobody has joined). */
    public BigDecimal currentUnitPrice(BuyingGroup g) {
        return PricingService.unitPriceFor(activeTiers(g), Math.max(1, g.getCommittedQuantity()));
    }

    /** Keeps every ACTIVE commitment's non-binding estimate in step with the group's current price. Clears the persistence context: call last. */
    public void refreshEstimates(BuyingGroup g) {
        commitments.refreshEstimates(g.getId(), currentUnitPrice(g), Money.scale(g.getCurrency()));
    }
}
