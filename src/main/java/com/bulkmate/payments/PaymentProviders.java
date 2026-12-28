package com.bulkmate.payments;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.config.BulkMateProperties;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Providers present in this deployment. Real ones appear here only once implemented AND configured with credentials. */
@Component
public class PaymentProviders {
    private final Map<String, PaymentProvider> byCode;
    private final BulkMateProperties props;

    public PaymentProviders(List<PaymentProvider> providers, BulkMateProperties props) {
        this.byCode = providers.stream().collect(Collectors.toMap(PaymentProvider::code, Function.identity()));
        this.props = props;
    }

    public PaymentProvider byCode(String code) {
        PaymentProvider p = byCode.get(code);
        if (p == null) throw ApiException.notFound("Payment provider " + code);
        return p;
    }

    public PaymentProvider active() {
        PaymentProvider p = byCode.get(props.payments().defaultProvider());
        if (p == null) {
            throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROVIDER_UNAVAILABLE",
                    "No payment provider is configured. Simulated payments are disabled and no real provider is implemented.");
        }
        return p;
    }

    public boolean available() {
        return byCode.containsKey(props.payments().defaultProvider());
    }

    public java.util.Set<String> codes() {
        return byCode.keySet();
    }
}
