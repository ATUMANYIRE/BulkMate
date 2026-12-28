package com.bulkmate.pricing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.settings.PlatformSettingsService;
import com.bulkmate.pricing.PricingService.Line;
import com.bulkmate.pricing.PricingService.TierInput;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PricingServiceTest {
    private final PlatformSettingsService settings = mock(PlatformSettingsService.class);
    private final PricingService pricing = new PricingService(settings);

    private static BigDecimal d(String s) {
        return new BigDecimal(s);
    }

    private static PriceTier tier(int min, String price) {
        PriceTier t = new PriceTier();
        t.setMinQuantity(min);
        t.setUnitPrice(d(price));
        return t;
    }

    private static List<TierInput> in(Object... v) {
        java.util.ArrayList<TierInput> l = new java.util.ArrayList<>();
        for (int i = 0; i < v.length; i += 2) l.add(new TierInput((Integer) v[i], d((String) v[i + 1])));
        return l;
    }

    @Test
    void validTiersPass() {
        pricing.validateTiers(in(1, "20.00", 50, "18.50", 100, "17"), "USD");
    }

    @Test
    void invalidTiersAreRejected() {
        List<List<TierInput>> bad = List.of(
                List.of(),                                    // empty
                in(5, "10"),                                  // does not start at 1
                in(1, "10", 1, "9"),                          // not increasing
                in(1, "10", 50, "11"),                        // bulk costs more
                in(1, "0"),                                   // zero price
                in(1, "-3"),                                  // negative price
                in(1, "10.12345"),                            // > 4 decimals
                in(1, "0.004"));                              // rounds to 0.00 USD
        for (List<TierInput> t : bad) {
            assertThatThrownBy(() -> pricing.validateTiers(t, "USD")).as(t.toString()).isInstanceOf(ApiException.class).extracting("code").isEqualTo("INVALID_TIERS");
        }
        assertThatThrownBy(() -> pricing.validateTiers(in(1, "0.4"), "RWF")).as("below one franc").isInstanceOf(ApiException.class);
    }

    @Test
    void picksTheHighestReachedTier() {
        List<PriceTier> t = List.of(tier(1, "20.00"), tier(50, "18.00"), tier(100, "15.00"));
        assertThat(PricingService.unitPriceFor(t, 1)).isEqualByComparingTo("20.00");
        assertThat(PricingService.unitPriceFor(t, 49)).isEqualByComparingTo("20.00");
        assertThat(PricingService.unitPriceFor(t, 50)).isEqualByComparingTo("18.00");
        assertThat(PricingService.unitPriceFor(t, 5000)).isEqualByComparingTo("15.00");
        assertThat(PricingService.unitPriceFor(t, 0)).isEqualByComparingTo("20.00");
    }

    @Test
    void nextTierSaysHowManyMoreUnitsUnlockIt() {
        List<PriceTier> t = List.of(tier(1, "20.00"), tier(50, "18.00"), tier(100, "15.00"));
        PricingService.NextTier n = PricingService.nextTier(t, 40);
        assertThat(n.minQuantity()).isEqualTo(50);
        assertThat(n.unitsToUnlock()).isEqualTo(10);
        assertThat(n.savingPerUnit()).isEqualByComparingTo("2.00");
        assertThat(PricingService.nextTier(t, 100)).isNull();
    }

    @Test
    void savingsAreNeverNegativeAndNeverInvented() {
        assertThat(PricingService.savings(d("25.00"), d("18.00"), 10, "USD")).isEqualByComparingTo("70.00");
        assertThat(PricingService.savings(d("15.00"), d("18.00"), 10, "USD")).isEqualByComparingTo("0.00");
        assertThat(PricingService.savings(null, d("18.00"), 10, "USD")).isNull();
    }

    @Test
    void finalCostsAddUpExactly() {
        when(settings.decimal("platform.fee.percent", "3.00")).thenReturn(d("3.00"));
        when(settings.decimal("platform.fee.fixed", "0.00")).thenReturn(d("0.50"));
        List<PricingService.CostBreakdown> out = pricing.finalize("USD", d("3.33"), d("10.00"),
                List.of(new Line(UUID.randomUUID(), 1), new Line(UUID.randomUUID(), 1), new Line(UUID.randomUUID(), 1)));
        assertThat(out.stream().map(PricingService.CostBreakdown::sharedCostShare).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("10.00");
        PricingService.CostBreakdown first = out.get(0);
        assertThat(first.goodsTotal()).isEqualByComparingTo("3.33");
        assertThat(first.platformFee()).isEqualByComparingTo("0.60");            // 3% of 3.33 = 0.10 + 0.50 fixed
        assertThat(first.total()).isEqualByComparingTo(first.goodsTotal().add(first.sharedCostShare()).add(first.platformFee()));
        assertThat(first.total().scale()).isEqualTo(2);
    }

    @Test
    void zeroDecimalCurrenciesNeverProduceFractions() {
        when(settings.decimal("platform.fee.percent", "3.00")).thenReturn(d("3.00"));
        when(settings.decimal("platform.fee.fixed", "0.00")).thenReturn(d("0"));
        PricingService.CostBreakdown c = pricing.finalize("RWF", d("1234"), BigDecimal.ZERO, List.of(new Line(UUID.randomUUID(), 7))).get(0);
        assertThat(c.total().scale()).isZero();
        assertThat(c.goodsTotal()).isEqualByComparingTo("8638");
        assertThat(c.platformFee()).isEqualByComparingTo("259");                  // 3% of 8638 = 259.14
    }
}
