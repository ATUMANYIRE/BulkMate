package com.bulkmate.ledger;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.identity.AuthenticatedUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** Read access to the books and the actions that never rewrite them. Under /api/v1/admin (ADMIN or SUPER_ADMIN); recording money movements needs SUPER_ADMIN. */
@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class LedgerAdminController {
    private final LedgerReconciliationService reconciliation;
    private final DiscrepancyService discrepancies;
    private final SettlementService settlements;
    private final JdbcTemplate jdbc;
    private final AuditService audit;

    /** Collected (still at the provider) and available (settled) money are separate accounts, never one number. */
    @GetMapping("/ledger/balances")
    public List<Map<String, Object>> balances() {
        return reconciliation.balances();
    }

    @GetMapping("/ledger/journals")
    public List<Map<String, Object>> journals(@RequestParam(required = false) UUID groupId, @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        int limit = Math.max(1, Math.min(size, 100));
        return jdbc.queryForList("SELECT j.id, j.reference, j.kind, j.currency, j.group_id, j.user_id, j.payment_transaction_id, j.refund_id, j.provider_code, j.source_event, j.reverses_journal_id, j.simulated, j.posted_at, "
                + "(SELECT json_agg(json_build_object('line', e.line, 'account', e.account_code, 'direction', e.direction, 'amount', e.amount) ORDER BY e.line) FROM ledger_entries e WHERE e.journal_id = j.id)::text AS entries "
                + "FROM ledger_journals j WHERE (?::uuid IS NULL OR j.group_id = ?) ORDER BY j.posted_at DESC, j.id LIMIT ? OFFSET ?", groupId, groupId, limit, (long) Math.max(0, page) * limit);
    }

    @PostMapping("/reconciliation/run")
    public LedgerReconciliationService.Report run(@AuthenticationPrincipal AuthenticatedUser me) {
        audit.record(me.id(), "LEDGER_RECONCILIATION_TRIGGERED", "Platform", "ledger", Map.of());
        return reconciliation.run();
    }

    @GetMapping("/reconciliation/discrepancies")
    public Map<String, Object> discrepancies(@RequestParam(required = false) String status, @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        if (status != null && !List.of("OPEN", "ACKNOWLEDGED", "RESOLVED").contains(status)) throw ApiException.badRequest("INVALID_STATUS", "Unknown status");
        int limit = Math.max(1, Math.min(size, 100));
        return Map.of("items", discrepancies.list(status, limit, Math.max(0, page) * limit), "total", discrepancies.count(status));
    }

    @PostMapping("/reconciliation/discrepancies/{id}/acknowledge")
    public DiscrepancyService.Row acknowledge(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return discrepancies.acknowledge(me.id(), id);
    }

    public record ResolveRequest(@NotBlank @Size(max = 400) String resolution, UUID reverseJournalId) {}

    @PostMapping("/reconciliation/discrepancies/{id}/resolve")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public DiscrepancyService.Row resolve(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody ResolveRequest r) {
        return discrepancies.resolve(me.id(), id, r.resolution(), r.reverseJournalId());
    }

    public record SettlementRequest(@NotBlank @Size(max = 32) String providerCode, @NotBlank @Size(min = 3, max = 3) String currency, @NotNull BigDecimal grossAmount, BigDecimal feeAmount,
                                    @NotBlank @Size(max = 128) String providerReference, @NotNull LocalDate settledOn) {}

    @PostMapping("/settlements")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public SettlementService.Settlement settle(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody SettlementRequest r) {
        return settlements.record(me.id(), r.providerCode().toUpperCase(), r.currency().toUpperCase(), r.grossAmount(), r.feeAmount(), r.providerReference(), r.settledOn(),
                com.bulkmate.payments.SimulatedPaymentProvider.CODE.equals(r.providerCode().toUpperCase()));
    }

    @GetMapping("/settlements")
    public List<SettlementService.Settlement> settlements(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        int limit = Math.max(1, Math.min(size, 100));
        return settlements.list(limit, Math.max(0, page) * limit);
    }
}
