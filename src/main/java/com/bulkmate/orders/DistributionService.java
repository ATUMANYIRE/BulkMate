package com.bulkmate.orders;

import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.Money;
import com.bulkmate.common.events.InternalEvents;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.ledger.PurchaseRecognitionService;
import com.bulkmate.orders.OrderRepositories.*;
import com.bulkmate.payments.PaymentIntent;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.RefundService;
import com.bulkmate.suppliers.PurchaseOrder;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Splits what the supplier actually delivered across the paid orders. Never allocates more than was purchased (checked here
 * AND by a database trigger). On a shortage every participant keeps the same fraction of their order (largest remainder) and
 * is refunded pro rata for the rest.
 */
@Service
@RequiredArgsConstructor
public class DistributionService {
    private static final Logger log = LoggerFactory.getLogger(DistributionService.class);
    private final OrderRepository orders;
    private final OrderAllocationRepository allocations;
    private final FulfillmentExceptionRepository exceptions;
    private final PaymentIntentRepository intents;
    private final RefundService refunds;
    private final PurchaseRecognitionService recognition;
    private final ApplicationEventPublisher events;

    @Transactional(propagation = Propagation.MANDATORY)
    public void distribute(BuyingGroup g, PurchaseOrder po) {
        List<CustomerOrder> list = orders.findByGroupIdOrderByCreatedAtAscIdAsc(g.getId()).stream()
                .filter(o -> o.getStatus() == CustomerOrder.Status.AWAITING_PURCHASE).toList();
        int[] qty = list.stream().mapToInt(CustomerOrder::getQuantity).toArray();
        int[] shares = split(qty, po.getPurchasedQuantity());
        java.util.Map<java.util.UUID, BigDecimal> kept = new java.util.HashMap<>();
        for (int i = 0; i < list.size(); i++) {
            CustomerOrder o = list.get(i);
            int share = shares[i];
            o.setPurchaseOrderId(po.getId());
            if (share > 0) allocate(o, po, share);
            o.setAllocatedQuantity(share);
            if (share == o.getQuantity()) {
                o.setStatus(CustomerOrder.Status.ALLOCATED);
                kept.put(o.getCommitmentId(), o.getAmountPaid());
                continue;
            }
            BigDecimal keep = share == 0 ? BigDecimal.ZERO
                    : Money.round(o.getAmountPaid().multiply(BigDecimal.valueOf(share)).divide(BigDecimal.valueOf(o.getQuantity()), 8, RoundingMode.HALF_UP), o.getCurrency());
            BigDecimal back = o.getAmountPaid().subtract(keep);
            kept.put(o.getCommitmentId(), keep);
            PaymentIntent intent = intents.findByCommitmentId(o.getCommitmentId()).orElseThrow();
            refunds.refund(intent, back, "SHORT_SUPPLY", "short:" + o.getId());
            o.setStatus(share == 0 ? CustomerOrder.Status.REFUNDED : CustomerOrder.Status.ALLOCATED);
            FulfillmentException ex = new FulfillmentException();
            ex.setOrderId(o.getId());
            ex.setGroupId(g.getId());
            ex.setType("SHORT_SUPPLY");
            ex.setDescription("Supplier delivered " + po.getPurchasedQuantity() + " of " + po.getOrderedQuantity() + " units; allocated " + share + " of "
                    + o.getQuantity() + " and refunded " + back + " " + o.getCurrency());
            exceptions.save(ex);
            log.info("Short supply on group {}: order {} allocated {}/{}", g.getId(), o.getId(), share, o.getQuantity());
        }
        recognition.recognize(g, po, kept);
        if (orders.countByGroupIdAndStatusNotIn(g.getId(), List.of(CustomerOrder.Status.DELIVERED, CustomerOrder.Status.CANCELLED, CustomerOrder.Status.REFUNDED)) == 0) {
            events.publishEvent(new InternalEvents.OrderSettled(g.getId()));
        }
    }

    /** Public so tests can prove the cap holds; the database trigger is the last line of defence. */
    @Transactional(propagation = Propagation.MANDATORY)
    public OrderAllocation allocate(CustomerOrder o, PurchaseOrder po, int quantity) {
        long already = allocations.allocatedFor(po.getId());
        if (po.getPurchasedQuantity() == null || already + quantity > po.getPurchasedQuantity()) {
            throw ApiException.conflict("ALLOCATION_EXCEEDS_PURCHASED", "Cannot allocate " + quantity + ": " + already + " of " + po.getPurchasedQuantity() + " purchased units are already allocated");
        }
        OrderAllocation a = new OrderAllocation();
        a.setOrderId(o.getId());
        a.setPurchaseOrderId(po.getId());
        a.setQuantity(quantity);
        return allocations.saveAndFlush(a);
    }

    /** Largest-remainder proportional split; everyone gets everything when supply covers demand. Sum never exceeds {@code supply}. */
    static int[] split(int[] want, int supply) {
        long total = Arrays.stream(want).asLongStream().sum();
        if (supply >= total) return want.clone();
        int[] out = new int[want.length];
        long[] rem = new long[want.length];
        long given = 0;
        for (int i = 0; i < want.length; i++) {
            long scaled = (long) want[i] * supply;
            out[i] = (int) (scaled / total);
            rem[i] = scaled % total;
            given += out[i];
        }
        Integer[] order = IntStream.range(0, want.length).boxed().toArray(Integer[]::new);
        Arrays.sort(order, Comparator.<Integer, Long>comparing(i -> rem[i]).reversed().thenComparing(i -> i));
        for (int k = 0; k < supply - given; k++) out[order[k]]++;
        return out;
    }
}
