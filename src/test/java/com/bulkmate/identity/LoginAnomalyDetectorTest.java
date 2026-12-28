package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LoginAnomalyDetectorTest {
    private static final class Ticking extends Clock {
        long now = Instant.parse("2026-12-24T10:00:00Z").toEpochMilli();

        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(now); }
    }

    @Test
    void manyAccountsFromOneAddressRaisesOneSignalPerWindow() {
        Ticking clock = new Ticking();
        var d = new LoginAnomalyDetector(clock);
        int raised = 0;
        for (int i = 0; i < 12; i++) {
            if (d.failure("203.0.113.9", "user" + i + "@example.com")) raised++;
            clock.now += 1000;
        }
        assertThat(raised).isEqualTo(1);
        clock.now += Duration.ofMinutes(11).toMillis();
        for (int i = 0; i < 12; i++) if (d.failure("203.0.113.9", "other" + i + "@example.com")) raised++;
        assertThat(raised).as("a new window may report again").isEqualTo(2);
    }

    @Test
    void oneAccountBeingGuessedIsNotSprayingAndOtherAddressesAreIndependent() {
        var d = new LoginAnomalyDetector(new Ticking());
        for (int i = 0; i < 50; i++) assertThat(d.failure("198.51.100.1", "victim@example.com")).isFalse();
        for (int i = 0; i < 5; i++) assertThat(d.failure("198.51.100." + (10 + i), "a" + i + "@example.com")).isFalse();
        assertThat(d.failure(null, "x")).isFalse();
    }
}
