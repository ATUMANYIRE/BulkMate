package com.bulkmate.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.Test;

class DistributionSplitTest {

    @Test
    void shortSupplyIsSharedProportionally() {
        assertThat(DistributionService.split(new int[]{60, 40}, 80)).containsExactly(48, 32);
    }

    @Test
    void enoughSupplyGivesEveryoneEverything() {
        assertThat(DistributionService.split(new int[]{5, 7, 1}, 13)).containsExactly(5, 7, 1);
        assertThat(DistributionService.split(new int[]{5, 7, 1}, 100)).containsExactly(5, 7, 1);
    }

    @Test
    void leftoverUnitsGoToTheLargestRemainderThenTheEarliestCommitment() {
        assertThat(DistributionService.split(new int[]{1, 1, 1}, 2)).containsExactly(1, 1, 0);
        assertThat(DistributionService.split(new int[]{10, 1}, 5)).containsExactly(5, 0);
    }

    @Test
    void zeroSupplyAllocatesNothing() {
        assertThat(DistributionService.split(new int[]{3, 4}, 0)).containsExactly(0, 0);
    }

    @Test
    void neverOverAllocatesAndNeverExceedsAWish() {
        Random r = new Random(42);
        for (int n = 0; n < 2000; n++) {
            int[] want = r.ints(1 + r.nextInt(8), 1, 500).toArray();
            int total = java.util.Arrays.stream(want).sum();
            int supply = r.nextInt(total + 1);
            int[] got = DistributionService.split(want, supply);
            assertThat(java.util.Arrays.stream(got).sum()).isEqualTo(supply);
            for (int i = 0; i < want.length; i++) assertThat(got[i]).isBetween(0, want[i]);
        }
    }
}
