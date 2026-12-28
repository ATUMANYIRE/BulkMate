package com.bulkmate.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.common.web.RedactingConverter;
import org.junit.jupiter.api.Test;

class RedactingConverterTest {
    @Test
    void masksSecretsTokensEmailsPhonesAndCards() {
        assertThat(RedactingConverter.redact("password=hunter2 and token: abc123")).doesNotContain("hunter2").doesNotContain("abc123");
        assertThat(RedactingConverter.redact("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")).doesNotContain("eyJhbGci");
        assertThat(RedactingConverter.redact("user jane.doe@example.com failed")).doesNotContain("jane.doe");
        assertThat(RedactingConverter.redact("charging +250788123456 now")).doesNotContain("788123456");
        assertThat(RedactingConverter.redact("card 4111111111111111 declined")).doesNotContain("4111111111111111");
        assertThat(RedactingConverter.redact("card 4111 1111 1111 1111 declined")).doesNotContain("1111 1111");
        assertThat(RedactingConverter.redact("card 4111-1111-1111-1111 declined")).doesNotContain("1111-1111");
    }

    @Test
    void leavesOrdinaryNumbersAlone() {
        String ids = "event 1766577600123456 after 42 retries, amount 25000 RWF, order 0b6c1f2e-1111-4222-8333-444455556666";
        assertThat(RedactingConverter.redact(ids)).as("a 16-digit number that fails the Luhn check is not a card").isEqualTo(ids);
        assertThat(RedactingConverter.redact(null)).isNull();
    }
}
