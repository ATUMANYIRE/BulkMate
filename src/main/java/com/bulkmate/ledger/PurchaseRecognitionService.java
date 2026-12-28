package com.bulkmate.ledger;

import com.bulkmate.commitments.Commitment;
import com.bulkmate.commitments.CommitmentRepositories.CommitmentRepository;
import com.bulkmate.common.domain.Money;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.ledger.LedgerService.Line;
import com.bulkmate.suppliers.PurchaseOrder;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Once the supplier has confirmed what it actually bought, the money held for participants is recognised: platform fees become revenue, what the
 * supplier is owed (confirmed quantity x confirmed unit cost, plus the confirmed shared cost) becomes a payable, and any difference between what
 * participants were charged and what the supplier is owed goes to PROCUREMENT_VARIANCE rather than being silently absorbed. Estimated or quoted
 * prices are never used here: only the confirmed purchase order.
 */
@Service
@RequiredArgsConstructor
public class PurchaseRecognitionService {
    private final CommitmentRepository commitments;
    private final LedgerService ledger;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    /** {@code keptByCommitment}: the part of each participant's payment that stays with the purchase (what is not refunded for short supply). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recognize(BuyingGroup g, PurchaseOrder po, Map<UUID, BigDecimal> keptByCommitment) {
        String cur = g.getCurrency();
        BigDecimal keptTotal = BigDecimal.ZERO, feeTotal = BigDecimal.ZERO;
        for (Commitment c : commitments.findAllById(keptByCommitment.keySet())) {
            BigDecimal kept = keptByCommitment.get(c.getId());
            if (kept == null || kept.signum() <= 0) continue;
            // split the kept amount across goods / shared cost / fee in proportion to what the participant was charged; parts sum exactly to kept
            long[] w = {minor(c.getFinalGoodsTotal(), cur), minor(c.getSharedCostShare(), cur), minor(c.getPlatformFee(), cur)};
            BigDecimal[] parts = Money.allocate(kept, w, cur);
            keptTotal = keptTotal.add(kept);
            feeTotal = feeTotal.add(parts[2]);
        }
        if (keptTotal.signum() <= 0) return;
        BigDecimal goods = Money.round(po.getUnitCost().multiply(BigDecimal.valueOf(po.getPurchasedQuantity())), cur);
        BigDecimal shared = Money.round(po.getSharedCost() == null ? BigDecimal.ZERO : po.getSharedCost(), cur);
        BigDecimal variance = keptTotal.subtract(feeTotal).subtract(goods).subtract(shared);

        boolean simulated = Boolean.TRUE.equals(jdbc.queryForObject("SELECT COALESCE(bool_or(t.simulated), false) FROM payment_transactions t JOIN payment_intents i ON i.id = t.intent_id WHERE i.group_id = ? AND t.status = 'SUCCEEDED'", Boolean.class, g.getId()));
        List<Line> lines = new ArrayList<>();
        lines.add(Line.debit(LedgerService.CUSTOMER_FUNDS, keptTotal));
        if (feeTotal.signum() > 0) lines.add(Line.credit(LedgerService.PLATFORM_FEE_REVENUE, feeTotal));
        if (goods.signum() > 0) lines.add(Line.credit(LedgerService.SUPPLIER_PAYABLE, goods));
        if (shared.signum() > 0) lines.add(Line.credit(LedgerService.SHARED_COSTS_PAYABLE, shared));
        if (variance.signum() > 0) lines.add(Line.credit(LedgerService.PROCUREMENT_VARIANCE, variance));
        else if (variance.signum() < 0) lines.add(Line.debit(LedgerService.PROCUREMENT_VARIANCE, variance.negate()));
        ledger.post(new LedgerService.Journal("RECOG-" + po.getId(), LedgerService.Kind.PURCHASE_RECOGNITION, cur, g.getId(), null, null, null, null, null,
                "purchase-order:" + po.getId(), "recognition:" + po.getId(), null, "Purchase recognised for group " + g.getId(), simulated, lines));
    }

    private static long minor(BigDecimal amount, String currency) {
        return amount == null ? 0 : Money.round(amount, currency).movePointRight(Money.scale(currency)).longValueExact();
    }
}
