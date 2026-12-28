package com.bulkmate.pricing;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.Money;
import com.bulkmate.common.settings.PlatformSettingsService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * All money maths in one place, BigDecimal only. Distinguishes advertised retail price (reference only), tier prices
 * (estimated by an organizer or quoted by a supplier) and verified costs (recorded on a purchase order).
 */
@Service
@RequiredArgsConstructor
public class PricingService {
    public static final int MAX_TIERS = 20;
    private final PlatformSettingsService settings;

    public record TierInput(int minQuantity, BigDecimal unitPrice) {}

    public record NextTier(int minQuantity, BigDecimal unitPrice, int unitsToUnlock, BigDecimal savingPerUnit) {}

    public record Line(UUID id, int quantity) {}

    public record CostBreakdown(BigDecimal unitPrice, int quantity, BigDecimal goodsTotal, BigDecimal sharedCostShare,
                                BigDecimal platformFee, BigDecimal total, String currency) {}

    /** Tiers must start at 1, strictly increase in quantity, never get MORE expensive at higher volume, and be payable in the currency. */
    public void validateTiers(List<TierInput> tiers, String currency) {
        if (tiers == null || tiers.isEmpty()) throw ApiException.badRequest("INVALID_TIERS", "At least one price tier is required");
        if (tiers.size() > MAX_TIERS) throw ApiException.badRequest("INVALID_TIERS", "At most " + MAX_TIERS + " price tiers are allowed");
        if (tiers.get(0).minQuantity() != 1) throw ApiException.badRequest("INVALID_TIERS", "The first tier must start at quantity 1");
        BigDecimal minPayable = BigDecimal.ONE.movePointLeft(Money.scale(currency));
        int prevQty = 0;
        BigDecimal prevPrice = null;
        for (TierInput t : tiers) {
            if (t.minQuantity() <= prevQty) throw ApiException.badRequest("INVALID_TIERS", "Tier quantities must be strictly increasing");
            if (t.unitPrice() == null || t.unitPrice().signum() <= 0) throw ApiException.badRequest("INVALID_TIERS", "Tier prices must be positive");
            if (t.unitPrice().stripTrailingZeros().scale() > Money.UNIT_PRICE_SCALE) throw ApiException.badRequest("INVALID_TIERS", "Tier prices support at most 4 decimals");
            if (Money.round(t.unitPrice(), currency).compareTo(minPayable) < 0) throw ApiException.badRequest("INVALID_TIERS", "Tier price is below the smallest payable amount in " + currency);
            if (prevPrice != null && t.unitPrice().compareTo(prevPrice) > 0) throw ApiException.badRequest("INVALID_TIERS", "A higher quantity tier cannot cost more per unit");
            prevQty = t.minQuantity();
            prevPrice = t.unitPrice();
        }
    }

    /** The highest tier whose minimum is reached by {@code quantity}. Quantity below the first tier uses the first tier. */
    public static BigDecimal unitPriceFor(List<PriceTier> tiers, int quantity) {
        BigDecimal price = tiers.get(0).getUnitPrice();
        for (PriceTier t : tiers) if (t.getMinQuantity() <= quantity) price = t.getUnitPrice();
        return price;
    }

    public static NextTier nextTier(List<PriceTier> tiers, int quantity) {
        BigDecimal current = unitPriceFor(tiers, quantity);
        for (PriceTier t : tiers) {
            if (t.getMinQuantity() > quantity) return new NextTier(t.getMinQuantity(), t.getUnitPrice(), t.getMinQuantity() - quantity, current.subtract(t.getUnitPrice()));
        }
        return null;
    }

    public BigDecimal feePercent() {
        return settings.decimal("platform.fee.percent", "3.00");
    }

    public BigDecimal feeFixed() {
        return settings.decimal("platform.fee.fixed", "0.00");
    }

    /** Final, exact participant costs: shared costs split by quantity (largest remainder, sums exactly), fee on each participant's goods. */
    public List<CostBreakdown> finalize(String currency, BigDecimal unitPrice, BigDecimal sharedTotal, List<Line> lines) {
        long[] weights = lines.stream().mapToLong(Line::quantity).toArray();
        BigDecimal[] shared = sharedTotal.signum() == 0 ? zeros(lines.size()) : Money.allocate(sharedTotal, weights, currency);
        BigDecimal pct = feePercent().movePointLeft(2), fixed = Money.round(feeFixed(), currency);
        List<CostBreakdown> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            int q = lines.get(i).quantity();
            BigDecimal goods = Money.round(unitPrice.multiply(BigDecimal.valueOf(q)), currency);
            BigDecimal fee = Money.round(goods.multiply(pct), currency).add(fixed);
            out.add(new CostBreakdown(unitPrice, q, goods, shared[i], fee, goods.add(shared[i]).add(fee), currency));
        }
        return out;
    }

    /** Non-binding estimate for one participant at the current progress (shared cost prorated by current quantity). */
    public CostBreakdown estimate(String currency, BigDecimal unitPrice, int quantity, BigDecimal sharedTotal, int totalCommitted) {
        return estimate(currency, unitPrice, quantity, sharedTotal, totalCommitted, feePercent(), feeFixed());
    }

    /** Same, with the fee settings supplied by a caller that prices many rows and reads the settings once. */
    public CostBreakdown estimate(String currency, BigDecimal unitPrice, int quantity, BigDecimal sharedTotal, int totalCommitted, BigDecimal feePercent, BigDecimal feeFixed) {
        BigDecimal goods = Money.round(unitPrice.multiply(BigDecimal.valueOf(quantity)), currency);
        BigDecimal share = totalCommitted <= 0 || sharedTotal.signum() == 0 ? Money.round(BigDecimal.ZERO, currency)
                : Money.round(sharedTotal.multiply(BigDecimal.valueOf(quantity)).divide(BigDecimal.valueOf(Math.max(totalCommitted, quantity)), 6, java.math.RoundingMode.HALF_UP), currency);
        BigDecimal fee = Money.round(goods.multiply(feePercent.movePointLeft(2)), currency).add(Money.round(feeFixed, currency));
        return new CostBreakdown(unitPrice, quantity, goods, share, fee, goods.add(share).add(fee), currency);
    }

    /** (retail - tier price) x quantity, never negative; null when no retail reference exists (nothing is invented). */
    public static BigDecimal savings(BigDecimal retailUnit, BigDecimal unitPrice, int quantity, String currency) {
        if (retailUnit == null || unitPrice == null) return null;
        BigDecimal s = retailUnit.subtract(unitPrice).multiply(BigDecimal.valueOf(quantity));
        return s.signum() < 0 ? Money.round(BigDecimal.ZERO, currency) : Money.round(s, currency);
    }

    private static BigDecimal[] zeros(int n) {
        BigDecimal[] z = new BigDecimal[n];
        java.util.Arrays.fill(z, BigDecimal.ZERO);
        return z;
    }
}
