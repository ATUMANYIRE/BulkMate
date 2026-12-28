package com.bulkmate.groups;

import static com.bulkmate.groups.GroupStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GroupStatusTest {

    @Test
    void happyPathIsLegalStepByStep() {
        List<GroupStatus> path = List.of(DRAFT, OPEN, TARGET_REACHED, LOCKED, PAYMENT_PENDING, FUNDED, PURCHASING, PURCHASED, DISTRIBUTING, COMPLETED);
        for (int i = 0; i + 1 < path.size(); i++) assertThat(path.get(i).canMoveTo(path.get(i + 1))).as(path.get(i) + " -> " + path.get(i + 1)).isTrue();
    }

    @Test
    void terminalStatesGoNowhere() {
        for (GroupStatus t : Set.of(COMPLETED, FAILED, CANCELLED)) {
            assertThat(t.isTerminal()).isTrue();
            for (GroupStatus other : values()) assertThat(t.canMoveTo(other)).as(t + " -> " + other).isFalse();
        }
    }

    @Test
    void nothingSkipsOrGoesBackwardsExceptTheTargetToggle() {
        assertThat(DRAFT.canMoveTo(LOCKED)).isFalse();
        assertThat(OPEN.canMoveTo(LOCKED)).isFalse();      // must pass through TARGET_REACHED
        assertThat(LOCKED.canMoveTo(FUNDED)).isFalse();    // must pass through PAYMENT_PENDING
        assertThat(FUNDED.canMoveTo(OPEN)).isFalse();
        assertThat(PURCHASED.canMoveTo(CANCELLED)).isFalse(); // the goods are bought; only distribution remains
        assertThat(DISTRIBUTING.canMoveTo(FAILED)).isFalse();
        assertThat(TARGET_REACHED.canMoveTo(OPEN)).isTrue();  // someone withdrew
    }

    @Test
    void everyStateCanReachATerminalStateOrCompletion() {
        for (GroupStatus s : values()) {
            Set<GroupStatus> seen = EnumSet.noneOf(GroupStatus.class);
            walk(s, seen);
            assertThat(seen.stream().anyMatch(GroupStatus::isTerminal)).as(s + " can finish").isTrue();
        }
    }

    @Test
    void moneyIsOnlyHeldWhileFundsMayHaveBeenCollected() {
        assertThat(EnumSet.allOf(GroupStatus.class).stream().filter(GroupStatus::mayHoldFunds))
                .containsExactlyInAnyOrder(PAYMENT_PENDING, FUNDED, PURCHASING, PURCHASED, DISTRIBUTING);
        assertThat(EnumSet.allOf(GroupStatus.class).stream().filter(GroupStatus::acceptsCommitments)).containsExactlyInAnyOrder(OPEN, TARGET_REACHED);
    }

    private static void walk(GroupStatus s, Set<GroupStatus> seen) {
        if (!seen.add(s)) return;
        for (GroupStatus n : values()) if (s.canMoveTo(n)) walk(n, seen);
    }
}
