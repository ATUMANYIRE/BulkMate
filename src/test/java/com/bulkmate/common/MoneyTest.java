package com.bulkmate.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.Money;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void roundsToTheCurrencysMinorUnit() {
        assertThat(Money.round(new BigDecimal("1.005"), "USD")).isEqualByComparingTo("1.01");
        assertThat(Money.round(new BigDecimal("1.005"), "USD").scale()).isEqualTo(2);
        assertThat(Money.round(new BigDecimal("1499.5"), "RWF")).isEqualByComparingTo("1500");
        assertThat(Money.round(new BigDecimal("1499.5"), "RWF").scale()).isZero();
        assertThat(Money.scale("KWD")).isEqualTo(3);
    }

    @Test
    void unknownCurrenciesAreRejected() {
        assertThatThrownBy(() -> Money.scale("XXQ")).isInstanceOf(ApiException.class).extracting("code").isEqualTo("INVALID_CURRENCY");
        assertThatThrownBy(() -> Money.scale("US")).isInstanceOf(ApiException.class);
    }

    @Test
    void allocationSumsExactlyToTheTotal() {
        BigDecimal[] parts = Money.allocate(new BigDecimal("10.00"), new long[]{1, 1, 1}, "USD");
        assertThat(parts).containsExactly(new BigDecimal("3.34"), new BigDecimal("3.33"), new BigDecimal("3.33"));
        assertThat(Money.allocate(new BigDecimal("100"), new long[]{1, 2}, "RWF")).containsExactly(new BigDecimal("33"), new BigDecimal("67"));
    }

    @Test
    void allocationNeverLosesOrInventsMinorUnits() {
        Random r = new Random(7);
        for (int n = 0; n < 1000; n++) {
            long[] w = r.longs(1 + r.nextInt(9), 1, 1000).toArray();
            BigDecimal total = new BigDecimal(r.nextInt(1_000_000)).movePointLeft(2);
            BigDecimal sum = Arrays.stream(Money.allocate(total, w, "USD")).reduce(BigDecimal.ZERO, BigDecimal::add);
            assertThat(sum).isEqualByComparingTo(total);
        }
    }

    @Test
    void allocationNeedsPositiveWeight() {
        assertThatThrownBy(() -> Money.allocate(BigDecimal.TEN, new long[]{0, 0}, "USD")).isInstanceOf(IllegalArgumentException.class);
    }
}
