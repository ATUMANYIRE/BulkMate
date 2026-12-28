package com.bulkmate.suppliers;

import com.bulkmate.catalog.CatalogQueryService;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.identity.Role;
import com.bulkmate.identity.UserRepository;
import com.bulkmate.suppliers.SupplierDtos.*;
import com.bulkmate.suppliers.SupplierRepositories.SupplierListingRepository;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SupplierService {
    private final SupplierRepository suppliers;
    private final SupplierListingRepository listings;
    private final UserRepository users;
    private final CatalogQueryService catalog;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final com.bulkmate.common.config.BulkMateProperties props;

    @Transactional
    public SupplierDto register(AuthenticatedUser me, SupplierRequest r) {
        if (suppliers.findByUserId(me.id()).isPresent()) throw ApiException.conflict("ALREADY_SUPPLIER", "This account already has a supplier profile");
        Supplier s = new Supplier();
        s.setUserId(me.id());
        apply(s, r);
        s.setIntegrationMode(Supplier.IntegrationMode.MANUAL);
        suppliers.save(s);
        users.findById(me.id()).orElseThrow().getRoles().add(Role.SUPPLIER);
        audit.record(me.id(), "SUPPLIER_REGISTERED", "Supplier", s.getId(), Map.of());
        return dto(s);
    }

    @Transactional(readOnly = true)
    public SupplierDto mine(UUID userId) {
        return dto(forUser(userId));
    }

    @Transactional
    public SupplierDto update(UUID userId, SupplierRequest r) {
        Supplier s = forUser(userId);
        apply(s, r);
        return dto(s);
    }

    @Transactional(readOnly = true)
    public PublicSupplierDto publicProfile(UUID id) {
        Supplier s = suppliers.findById(id).filter(x -> x.getStatus() != Supplier.Status.PENDING_VERIFICATION).orElseThrow(() -> ApiException.notFound("Supplier"));
        SupplierDto d = dto(s);
        return new PublicSupplierDto(s.getId(), s.getBusinessName(), s.getCountryCode(), s.getStatus(), s.getCompletedOrders(), s.getFailedOrders(), d.reliability(), d.averageRating(), d.reviewCount());
    }

    // ---- listings -------------------------------------------------------------------------------------------------------

    @Transactional
    public ListingDto addListing(UUID userId, ListingRequest r) {
        Supplier s = forUser(userId);
        var variant = catalog.canonicalVariant(r.variantId());
        SupplierListing l = listings.findBySupplierIdAndVariantId(s.getId(), variant.getId()).orElseGet(SupplierListing::new);
        l.setSupplierId(s.getId());
        l.setVariantId(variant.getId());
        l.setSupplierSku(r.supplierSku());
        l.setMinOrderQuantity(r.minOrderQuantity() == null ? 1 : r.minOrderQuantity());
        l.setLeadTimeDays(r.leadTimeDays());
        l.setActive(true);
        return dto(listings.save(l));
    }

    @Transactional(readOnly = true)
    public List<ListingDto> listings(UUID userId) {
        return listings.findBySupplierIdOrderByCreatedAtDesc(forUser(userId).getId()).stream().map(SupplierService::dto).toList();
    }

    @Transactional
    public void removeListing(UUID userId, UUID listingId) {
        Supplier s = forUser(userId);
        SupplierListing l = listings.findById(listingId).filter(x -> x.getSupplierId().equals(s.getId())).orElseThrow(() -> ApiException.notFound("Listing"));
        listings.delete(l);
    }

    public boolean canSource(UUID supplierId, UUID variantId) {
        return listings.findBySupplierIdAndVariantId(supplierId, variantId).filter(SupplierListing::isActive).isPresent();
    }

    // ---- admin ----------------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<SupplierDto> list(Supplier.Status status, Pageable p) {
        return PageResponse.of(status == null ? suppliers.findAll(p) : suppliers.findByStatus(status, p), this::dto);
    }

    @Transactional
    public SupplierDto setStatus(UUID actor, UUID id, Supplier.Status status) {
        Supplier s = suppliers.findById(id).orElseThrow(() -> ApiException.notFound("Supplier"));
        s.setStatus(status);
        audit.record(actor, "SUPPLIER_" + status, "Supplier", id, Map.of());
        return dto(s);
    }

    @Transactional
    public SupplierDto setIntegrationMode(UUID actor, UUID id, Supplier.IntegrationMode mode) {
        Supplier s = suppliers.findById(id).orElseThrow(() -> ApiException.notFound("Supplier"));
        if (mode == Supplier.IntegrationMode.API) {
            throw new ApiException(org.springframework.http.HttpStatus.NOT_IMPLEMENTED, "SUPPLIER_API_NOT_IMPLEMENTED", "No supplier API integration is implemented; use MANUAL or SIMULATED");
        }
        if (mode == Supplier.IntegrationMode.SIMULATED && !props.procurement().simulatedSupplierEnabled()) {
            throw ApiException.conflict("SIMULATION_DISABLED", "Simulated suppliers are disabled in this environment");
        }
        s.setIntegrationMode(mode);
        audit.record(actor, "SUPPLIER_MODE_" + mode, "Supplier", id, Map.of());
        return dto(s);
    }

    // ---- helpers --------------------------------------------------------------------------------------------------------

    public Supplier forUser(UUID userId) {
        return suppliers.findByUserId(userId).orElseThrow(() -> ApiException.notFound("Supplier profile"));
    }

    public Supplier activeForUser(UUID userId) {
        Supplier s = forUser(userId);
        if (s.getStatus() != Supplier.Status.ACTIVE) throw ApiException.forbidden("Your supplier account is not active (" + s.getStatus() + ")");
        return s;
    }

    private void apply(Supplier s, SupplierRequest r) {
        s.setBusinessName(r.businessName().trim());
        s.setContactName(r.contactName());
        s.setContactEmail(r.contactEmail().trim().toLowerCase());
        s.setContactPhone(r.contactPhone());
        s.setCountryCode(r.countryCode() == null ? null : r.countryCode().toUpperCase());
        s.setAddressText(r.addressText());
    }

    SupplierDto dto(Supplier s) {
        int done = s.getCompletedOrders() + s.getFailedOrders();
        Double reliability = done == 0 ? null : Math.round(10000.0 * s.getCompletedOrders() / done) / 10000.0;
        Map<String, Object> agg = jdbc.queryForMap("SELECT COALESCE(AVG(rating), 0) AS avg, COUNT(*) AS n FROM reviews WHERE supplier_id = ?", s.getId());
        int n = ((Number) agg.get("n")).intValue();
        Double avg = n == 0 ? null : Math.round(100.0 * ((Number) agg.get("avg")).doubleValue()) / 100.0;
        return new SupplierDto(s.getId(), s.getBusinessName(), s.getContactName(), s.getContactEmail(), s.getContactPhone(), s.getCountryCode(), s.getStatus(),
                s.getIntegrationMode(), s.getTotalOrders(), s.getCompletedOrders(), s.getFailedOrders(), reliability, avg, n);
    }

    static ListingDto dto(SupplierListing l) {
        return new ListingDto(l.getId(), l.getVariantId(), l.getSupplierSku(), l.getMinOrderQuantity(), l.getLeadTimeDays(), l.isActive());
    }
}
