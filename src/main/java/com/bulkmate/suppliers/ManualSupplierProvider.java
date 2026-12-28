package com.bulkmate.suppliers;

import org.springframework.stereotype.Component;

/** Real-world default: a human at the supplier confirms the purchase through the supplier API (or an admin does it on their behalf). */
@Component
public class ManualSupplierProvider implements SupplierProvider {
    @Override
    public Supplier.IntegrationMode mode() {
        return Supplier.IntegrationMode.MANUAL;
    }

    @Override
    public Result submit(PurchaseOrder po) {
        return Result.awaiting();
    }
}
