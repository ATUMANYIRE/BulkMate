package com.bulkmate.suppliers;

import com.bulkmate.common.api.ApiException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class SupplierProviders {
    private final Map<Supplier.IntegrationMode, SupplierProvider> byMode;

    public SupplierProviders(List<SupplierProvider> all) {
        byMode = all.stream().collect(Collectors.toMap(SupplierProvider::mode, Function.identity()));
    }

    public SupplierProvider forMode(Supplier.IntegrationMode mode) {
        SupplierProvider p = byMode.get(mode);
        if (p == null) throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "SUPPLIER_INTEGRATION_UNAVAILABLE", "Supplier integration mode " + mode + " is not available");
        return p;
    }
}
