package com.bulkmate.administration;

import com.bulkmate.administration.AdminDtos.*;
import com.bulkmate.catalog.CatalogDtos.CategoryDto;
import com.bulkmate.catalog.CatalogDtos.CategoryRequest;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.ecommerce.EcommerceProviderEntity;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupDtos.CancelRequest;
import com.bulkmate.groups.GroupDtos.GroupDto;
import com.bulkmate.groups.GroupLifecycleService;
import com.bulkmate.groups.GroupService;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.identity.Role;
import com.bulkmate.identity.UserStatus;
import com.bulkmate.orders.FulfillmentService;
import com.bulkmate.orders.OrderDtos.*;
import com.bulkmate.payments.PaymentIntent;
import com.bulkmate.payments.PaymentIntentService;
import com.bulkmate.payments.PaymentReconciliationService;
import com.bulkmate.payments.PaymentRepositories.PaymentIntentRepository;
import com.bulkmate.payments.PaymentRepositories.RefundRepository;
import com.bulkmate.payments.RefundService;
import com.bulkmate.suppliers.ProcurementService;
import com.bulkmate.suppliers.Supplier;
import com.bulkmate.suppliers.SupplierDtos.*;
import com.bulkmate.suppliers.SupplierService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** Everything under /api/v1/admin requires ADMIN or SUPER_ADMIN (enforced in SecurityConfig); settings writes need SUPER_ADMIN. */
@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminController {
    private final AdminService admin;
    private final SupplierService suppliers;
    private final ProcurementService procurement;
    private final GroupService groups;
    private final GroupLifecycleService lifecycle;
    private final FulfillmentService fulfillment;
    private final PaymentIntentRepository intents;
    private final RefundRepository refunds;
    private final RefundService refundService;
    private final PaymentReconciliationService reconciliation;
    private final AuditService audit;

    // users
    @GetMapping("/users")
    public PageResponse<AdminUserDto> users(@RequestParam(required = false) String q, @RequestParam(required = false) UserStatus status, Pageable p) {
        return admin.users(q, status, SortGuard.apply(p, Map.of("createdAt", "createdAt", "email", "email"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    @PostMapping("/users/{id}/suspend")
    public AdminUserDto suspend(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody(required = false) ReasonRequest r) {
        return admin.setStatus(me, id, UserStatus.SUSPENDED, r == null ? null : r.reason());
    }

    @PostMapping("/users/{id}/activate")
    public AdminUserDto activate(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return admin.setStatus(me, id, UserStatus.ACTIVE, null);
    }

    @PutMapping("/users/{id}/roles")
    public AdminUserDto roles(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody RolesRequest r) {
        return admin.setRoles(me, id, r.roles());
    }

    // groups
    @GetMapping("/groups")
    public PageResponse<GroupDto> groups(@AuthenticationPrincipal AuthenticatedUser me, @RequestParam(required = false) List<GroupStatus> status, Pageable p) {
        return groups.search(me, new GroupService.Filter(null, status, null, null, null, null, null, null, null, null, null), p);
    }

    @PostMapping("/groups/{id}/cancel")
    public GroupDto cancelGroup(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody(required = false) CancelRequest r) {
        return lifecycle.cancel(me, id, r == null ? null : r.reason());
    }

    @PostMapping("/groups/{id}/purchase-orders")
    @ResponseStatus(HttpStatus.CREATED)
    public PurchaseOrderDto createPurchaseOrder(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody ManualPurchaseOrderRequest r) {
        return procurement.createManual(me, id, r);
    }

    @GetMapping("/groups/{id}/purchase-orders")
    public List<PurchaseOrderDto> purchaseOrders(@PathVariable UUID id) {
        return procurement.forGroup(id);
    }

    @PostMapping("/sweep")
    public Map<String, Object> sweep(@AuthenticationPrincipal AuthenticatedUser me) {
        audit.record(me.id(), "ADMIN_SWEEP_TRIGGERED", "Platform", "deadlines", Map.of());
        return Map.of("deadlines", lifecycle.processDeadlines(), "paymentDeadlines", lifecycle.processPaymentDeadlines());
    }

    // suppliers
    @GetMapping("/suppliers")
    public PageResponse<SupplierDto> suppliers(@RequestParam(required = false) Supplier.Status status, Pageable p) {
        return suppliers.list(status, SortGuard.apply(p, Map.of("createdAt", "createdAt", "businessName", "businessName"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    @PostMapping("/suppliers/{id}/approve")
    public SupplierDto approve(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return suppliers.setStatus(me.id(), id, Supplier.Status.ACTIVE);
    }

    @PostMapping("/suppliers/{id}/suspend")
    public SupplierDto suspendSupplier(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return suppliers.setStatus(me.id(), id, Supplier.Status.SUSPENDED);
    }

    public record ModeRequest(@jakarta.validation.constraints.NotNull Supplier.IntegrationMode mode) {}

    @PutMapping("/suppliers/{id}/integration-mode")
    public SupplierDto mode(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody ModeRequest r) {
        return suppliers.setIntegrationMode(me.id(), id, r.mode());
    }

    // payments
    @GetMapping("/payments/intents")
    public PageResponse<PaymentIntentService.IntentDto> intents(@RequestParam(required = false) PaymentIntent.Status status, Pageable p) {
        Pageable sp = SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt"));
        var page = status == null ? intents.findAll(sp) : intents.findByStatus(status, sp);
        return PageResponse.of(page, PaymentIntentService::dto);
    }

    @GetMapping("/refunds")
    public PageResponse<PaymentIntentService.RefundDto> refunds(@RequestParam(required = false) String status, Pageable p) {
        Pageable sp = SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt"));
        return PageResponse.of(status == null ? refunds.findAll(sp) : refunds.findByStatus(status, sp), PaymentIntentService::dto);
    }

    @PostMapping("/refunds/{id}/retry")
    @Transactional
    public PaymentIntentService.RefundDto retryRefund(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        var r = refunds.findById(id).orElseThrow(() -> ApiException.notFound("Refund"));
        var intent = intents.findById(r.getIntentId()).orElseThrow();
        audit.record(me.id(), "REFUND_RETRY_REQUESTED", "Refund", id, Map.of("intentId", r.getIntentId(), "amount", r.getAmount(), "status", r.getStatus()));
        return PaymentIntentService.dto(refundService.retry(r, intent));
    }

    @PostMapping("/payments/reconcile")
    public PaymentReconciliationService.Report reconcile(@AuthenticationPrincipal AuthenticatedUser me) {
        audit.record(me.id(), "PAYMENT_RECONCILIATION_TRIGGERED", "Platform", "payments", Map.of());
        return reconciliation.reconcile();
    }

    // fraud, disputes, exceptions
    @GetMapping("/fraud-flags")
    public PageResponse<FlagDto> flags(@RequestParam(required = false) String status, Pageable p) {
        return admin.flags(status, SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    @PostMapping("/fraud-flags/{id}/resolve")
    public FlagDto resolveFlag(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody FlagResolution r) {
        return admin.resolveFlag(me, id, r.status());
    }

    @GetMapping("/disputes")
    public PageResponse<DisputeDto> disputes(@RequestParam(defaultValue = "OPEN") String status, Pageable p) {
        return fulfillment.disputesByStatus(status, p);
    }

    @PostMapping("/disputes/{id}/resolve")
    public DisputeDto resolveDispute(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody ResolveRequest r) {
        return fulfillment.resolveDispute(me, id, r);
    }

    @GetMapping("/exceptions")
    public PageResponse<ExceptionDto> exceptions(Pageable p) {
        return fulfillment.openExceptions(p);
    }

    @PostMapping("/exceptions/{id}/resolve")
    public ExceptionDto resolveException(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody ResolveRequest r) {
        return fulfillment.resolveException(me, id, r);
    }

    // catalog administration
    @PostMapping("/categories")
    @ResponseStatus(HttpStatus.CREATED)
    public CategoryDto createCategory(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody CategoryRequest r) {
        return admin.createCategory(me, r);
    }

    @PutMapping("/categories/{id}")
    public CategoryDto updateCategory(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody CategoryRequest r) {
        return admin.updateCategory(me, id, r);
    }

    @DeleteMapping("/categories/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteCategory(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        admin.deleteCategory(me, id);
    }

    @PutMapping("/ecommerce/providers/{code}")
    public Map<String, Object> toggleProvider(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable String code, @RequestBody ProviderToggle t) {
        EcommerceProviderEntity p = admin.toggleProvider(me, code, t.enabled());
        return Map.of("code", p.getCode(), "enabled", p.isEnabled());
    }

    // platform settings and audit
    @GetMapping("/settings")
    public List<SettingDto> settings() {
        return admin.settings();
    }

    @PutMapping("/settings/{key}")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public SettingDto setSetting(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable String key, @Valid @RequestBody SettingRequest r) {
        return admin.updateSetting(me, key, r.value());
    }

    @GetMapping("/audit-logs")
    public PageResponse<AuditDto> audit(@RequestParam(required = false) String action, @RequestParam(required = false) UUID actor,
                                        @RequestParam(required = false) String entityType, Pageable p) {
        return admin.auditLogs(action, actor, entityType, SortGuard.apply(p, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }
}
