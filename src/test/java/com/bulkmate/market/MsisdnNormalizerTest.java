package com.bulkmate.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.support.TestProps;
import org.junit.jupiter.api.Test;

class MsisdnNormalizerTest {
    private final MsisdnNormalizer n = new MsisdnNormalizer(TestProps.strict());

    @Test
    void everyWayOfWritingTheSameNumberGivesOneE164Form() {
        for (String in : new String[]{"0788 123 456", "788123456", "250788123456", "+250 788-123-456", "00250788123456", " +250(788)123456 ", "0788.123.456"}) {
            assertThat(n.normalize(in).e164()).as(in).isEqualTo("+250788123456");
        }
        assertThat(n.normalize("0788123456").nationalNumber()).isEqualTo("788123456");
    }

    @Test
    void rejectsWhatIsNotARwandanMobileNumber() {
        for (String in : new String[]{null, "", "   ", "abc", "078812345", "07881234567", "+254712345678", "+250 288 123 456", "0288123456", "+250788123456; DROP TABLE", "12345"}) {
            assertThatThrownBy(() -> n.normalize(in)).as(String.valueOf(in)).isInstanceOf(ApiException.class).hasMessageNotContaining("DROP");
        }
    }

    @Test
    void theNetworkIsOnlyAHint_neverACertainty() {
        // the prefix table is configuration; an empty table gives no hint at all, and a number is still valid without one
        var m = n.normalize("0788123456");
        assertThat(m.networkHint()).isNull();           // TestProps has no prefix table: nothing is guessed
        assertThat(m.e164()).isEqualTo("+250788123456");
    }
}
