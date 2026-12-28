package com.bulkmate.suppliers;

import com.bulkmate.outbox.OutboxEvent;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxHandler;
import com.bulkmate.outbox.OutboxPayloads.PurchaseOrderSubmit;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.suppliers.SupplierRepositories.PurchaseOrderRepository;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends a submitted purchase order to its supplier integration with no transaction and no group lock held, then records the answer in a
 * short transaction. An exception from the supplier call is retried with backoff and finally dead-lettered; the order stays SUBMITTED meanwhile.
 */
@Component
@RequiredArgsConstructor
class PurchaseOrderSubmitHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final PurchaseOrderRepository pos;
    private final SupplierRepository suppliers;
    private final SupplierProviders providers;
    private final ProcurementService procurement;
    private final TransactionTemplate tx;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.PURCHASE_ORDER_SUBMIT;
    }

    @Override
    public void handle(OutboxEvent e) {
        var p = outbox.read(e, PurchaseOrderSubmit.class);
        record Plan(SupplierProvider provider, PurchaseOrder po) {}
        Plan plan = tx.execute(s -> {
            PurchaseOrder po = pos.findById(p.purchaseOrderId()).orElse(null);
            if (po == null || po.getStatus() != PurchaseOrder.Status.SUBMITTED) return null;
            return new Plan(providers.forMode(suppliers.findById(po.getSupplierId()).orElseThrow().getIntegrationMode()), po);
        });
        if (plan == null) return;
        SupplierProvider.Result res = plan.provider().submit(plan.po());
        procurement.applyDeferred(p.purchaseOrderId(), res);
    }
}
