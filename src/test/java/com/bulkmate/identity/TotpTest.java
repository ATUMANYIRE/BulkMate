package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TotpTest {
    private static final byte[] RFC_SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @Test
    void matchesTheRfc6238TestVectors() {
        // RFC 6238 appendix B (SHA-1); the RFC lists 8 digits, the 6-digit code is the last six of them
        assertThat(Totp.code(RFC_SECRET, 59 / 30)).isEqualTo("287082");
        assertThat(Totp.code(RFC_SECRET, 1111111109L / 30)).isEqualTo("081804");
        assertThat(Totp.code(RFC_SECRET, 1111111111L / 30)).isEqualTo("050471");
        assertThat(Totp.code(RFC_SECRET, 1234567890L / 30)).isEqualTo("005924");
        assertThat(Totp.code(RFC_SECRET, 2000000000L / 30)).isEqualTo("279037");
    }

    @Test
    void acceptsOneStepOfDriftEitherSideButNoMore_andRejectsMalformedCodes() {
        long now = 1_700_000_000L / 30;
        assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now), now)).isEqualTo(now);
        assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now - 1), now)).isEqualTo(now - 1);
        assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now + 1), now)).isEqualTo(now + 1);
        assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now + 2), now)).isEqualTo(-1);
        assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now - 2), now)).isEqualTo(-1);
        for (String bad : new String[]{null, "", "12345", "1234567", "abcdef", "12 456"}) assertThat(Totp.match(RFC_SECRET, bad, now)).isEqualTo(-1);
    }

    @Test
    void base32MatchesRfc4648() {
        assertThat(Totp.base32("".getBytes())).isEmpty();
        assertThat(Totp.base32("f".getBytes())).isEqualTo("MY");
        assertThat(Totp.base32("fo".getBytes())).isEqualTo("MZXQ");
        assertThat(Totp.base32("foobar".getBytes())).isEqualTo("MZXW6YTBOI");
        assertThat(Totp.base32(RFC_SECRET)).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
    }
}
