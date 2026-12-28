package com.bulkmate.suppliers;

import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.notifications.NotificationService;
import com.bulkmate.outbox.OutboxEvent;
import com.bulkmate.outbox.OutboxEventType;
import com.bulkmate.outbox.OutboxException;
import com.bulkmate.outbox.OutboxHandler;
import com.bulkmate.outbox.OutboxPayloads.SupplierQuoteRequest;
import com.bulkmate.outbox.OutboxPayloads.SupplierStatusUpdate;
import com.bulkmate.outbox.OutboxService;
import com.bulkmate.suppliers.SupplierRepositories.PurchaseOrderRepository;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Tells a supplier that an organizer wants a quote. API-integrated suppliers would be contacted here too; today every supplier is reached by notification/e-mail. */
@Component
@RequiredArgsConstructor
class SupplierQuoteRequestHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final BuyingGroupRepository groups;
    private final SupplierRepository suppliers;
    private final NotificationService notifications;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.SUPPLIER_QUOTE_REQUEST;
    }

    @Override
    public void handle(OutboxEvent e) {
        SupplierQuoteRequest p = outbox.read(e, SupplierQuoteRequest.class);
        var group = groups.findById(p.groupId()).orElseThrow(() -> OutboxException.permanent("GROUP_GONE", "Group no longer exists"));
        var supplier = suppliers.findById(p.supplierId()).orElseThrow(() -> OutboxException.permanent("SUPPLIER_GONE", "Supplier no longer exists"));
        notifications.notify(supplier.getUserId(), "QUOTE_REQUESTED", "A group wants a quote",
                "\"" + group.getTitle() + "\" needs a supplier quote (target " + group.getTargetQuantity() + " " + group.getUnitLabel() + "). Submit one before the deadline.",
                Map.of("groupId", group.getId()), "QUOTE_REQUESTED:" + group.getId() + ":" + supplier.getId());
    }
}

/** A purchase order changed state at the supplier: the organizer hears about it. */
@Component
@RequiredArgsConstructor
class SupplierStatusUpdateHandler implements OutboxHandler {
    private final OutboxService outbox;
    private final PurchaseOrderRepository pos;
    private final BuyingGroupRepository groups;
    private final NotificationService notifications;

    @Override
    public OutboxEventType type() {
        return OutboxEventType.SUPPLIER_STATUS_UPDATE;
    }

    @Override
    public void handle(OutboxEvent e) {
        SupplierStatusUpdate p = outbox.read(e, SupplierStatusUpdate.class);
        var po = pos.findById(p.purchaseOrderId()).orElseThrow(() -> OutboxException.permanent("PO_GONE", "Purchase order no longer exists"));
        var group = groups.findById(po.getGroupId()).orElseThrow();
        boolean ok = "PURCHASED".equals(p.status());
        notifications.notify(group.getOrganizerId(), ok ? "SUPPLIER_CONFIRMED" : "SUPPLIER_REJECTED", ok ? "Supplier confirmed the purchase" : "Supplier could not fulfil the order",
                ok ? "The supplier confirmed " + po.getPurchasedQuantity() + " of " + po.getOrderedQuantity() + " for \"" + group.getTitle() + "\"."
                        : "The supplier could not fulfil the order for \"" + group.getTitle() + "\"; participants are being refunded.",
                Map.of("groupId", group.getId(), "purchaseOrderId", po.getId()), "SUPPLIER_STATUS:" + po.getId() + ":" + p.status());
    }
}
