package com.bulkmate.groups;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** Group lifecycle. {@link #canMoveTo} is the single source of truth for legal transitions; services never set status directly. */
public enum GroupStatus {
    DRAFT, OPEN, TARGET_REACHED, LOCKED, PAYMENT_PENDING, FUNDED, PURCHASING, PURCHASED, DISTRIBUTING, COMPLETED, FAILED, CANCELLED;

    private static final Map<GroupStatus, Set<GroupStatus>> NEXT = Map.ofEntries(
            Map.entry(DRAFT, EnumSet.of(OPEN, CANCELLED)),
            Map.entry(OPEN, EnumSet.of(TARGET_REACHED, FAILED, CANCELLED)),
            Map.entry(TARGET_REACHED, EnumSet.of(OPEN, LOCKED, FAILED, CANCELLED)),
            Map.entry(LOCKED, EnumSet.of(PAYMENT_PENDING, FAILED, CANCELLED)),
            Map.entry(PAYMENT_PENDING, EnumSet.of(FUNDED, FAILED, CANCELLED)),
            Map.entry(FUNDED, EnumSet.of(PURCHASING, FAILED, CANCELLED)),
            Map.entry(PURCHASING, EnumSet.of(PURCHASED, FAILED, CANCELLED)),
            Map.entry(PURCHASED, EnumSet.of(DISTRIBUTING)),
            Map.entry(DISTRIBUTING, EnumSet.of(COMPLETED)),
            Map.entry(COMPLETED, EnumSet.noneOf(GroupStatus.class)),
            Map.entry(FAILED, EnumSet.noneOf(GroupStatus.class)),
            Map.entry(CANCELLED, EnumSet.noneOf(GroupStatus.class)));

    public boolean canMoveTo(GroupStatus next) {
        return NEXT.get(this).contains(next);
    }

    public boolean isTerminal() {
        return NEXT.get(this).isEmpty();
    }

    /** Participants may still join, change or withdraw commitments. */
    public boolean acceptsCommitments() {
        return this == OPEN || this == TARGET_REACHED;
    }

    /** Money may have been collected: leaving this state requires refunds. */
    public boolean mayHoldFunds() {
        return this == PAYMENT_PENDING || this == FUNDED || this == PURCHASING || this == PURCHASED || this == DISTRIBUTING;
    }
}
