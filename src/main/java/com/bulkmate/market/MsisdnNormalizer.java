package com.bulkmate.market;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.config.BulkMateProperties;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Turns whatever a person types into one E.164 form ("+250788123456") for the configured launch market, or rejects it.
 * The network is only ever a HINT from a configurable prefix table: number portability means the prefix does not prove who the
 * subscriber's operator is today, so callers must let the participant choose the network and/or ask the provider to validate the wallet.
 */
@Component
@RequiredArgsConstructor
public class MsisdnNormalizer {
    private final BulkMateProperties props;

    public record Msisdn(String e164, String nationalNumber, String networkHint) {}

    /** Accepts "0788 123 456", "788123456", "250788123456", "+250 788-123-456", "00250788123456". */
    public Msisdn normalize(String input) {
        var m = props.market();
        if (input == null || input.isBlank()) throw invalid("A phone number is required");
        String s = input.strip();
        if (!s.matches("[0-9+()\\-.\\s]{6,25}")) throw invalid("The phone number contains characters that are not allowed");
        boolean plus = s.startsWith("+");
        String digits = s.replaceAll("[^0-9]", "");
        String cc = m.callingCode();
        String national;
        if (plus || digits.startsWith("00")) {
            String d = digits.startsWith("00") ? digits.substring(2) : digits;
            if (!d.startsWith(cc)) throw invalid("Only +" + cc + " (" + m.country() + ") numbers are supported");
            national = d.substring(cc.length());
        } else if (digits.startsWith(cc) && digits.length() == cc.length() + m.nationalNumberLength()) {
            national = digits.substring(cc.length());
        } else if (digits.startsWith("0") && digits.length() == m.nationalNumberLength() + 1) {
            national = digits.substring(1);                   // national trunk prefix
        } else {
            national = digits;
        }
        if (national.length() != m.nationalNumberLength()) throw invalid("A " + m.country() + " mobile number has " + m.nationalNumberLength() + " digits after the country code");
        if (m.mobileLeadingDigits().stream().noneMatch(national::startsWith)) throw invalid("That is not a mobile number");
        return new Msisdn("+" + cc + national, national, networkHint(national).orElse(null));
    }

    public Optional<String> networkHint(String nationalNumber) {
        Map<String, String> hints = props.market().networkPrefixHints();
        if (hints == null) return Optional.empty();
        return hints.entrySet().stream().filter(e -> nationalNumber.startsWith(e.getKey())).max(java.util.Comparator.comparingInt(e -> e.getKey().length())).map(Map.Entry::getValue);
    }

    private static ApiException invalid(String why) {
        return ApiException.badRequest("INVALID_PHONE_NUMBER", why);
    }
}
