package com.bulkmate.market;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.identity.AuthenticatedUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

interface DeliveryZoneRepository extends JpaRepository<DeliveryZone, UUID> {
    List<DeliveryZone> findByCountryCodeAndActiveTrueOrderByName(String countryCode);

    List<DeliveryZone> findAllByOrderByCountryCodeAscCodeAsc();
}

/** Delivery zones per country. Public read of active zones; admin write. Not yet used by group pricing (documented in RWANDA_PAYMENTS.md). */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class DeliveryZoneController {
    private final DeliveryZoneRepository zones;
    private final AuditService audit;
    private final JdbcTemplate jdbc;

    public record ZoneDto(UUID id, String countryCode, String code, String name, String currency, BigDecimal fee, boolean active) {}

    public record ZoneRequest(
            @NotBlank @Pattern(regexp = "[A-Za-z]{2}") String countryCode,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{1,40}") String code,
            @NotBlank @Size(max = 100) String name,
            @NotBlank @Pattern(regexp = "[A-Za-z]{3}") String currency,
            @NotNull @DecimalMin("0") BigDecimal fee,
            Boolean active) {}

    @GetMapping("/delivery-zones")
    public List<ZoneDto> list(@RequestParam(required = false) String country, @Value("${bulkmate.market.country:RW}") String defaultCountry) {
        String c = (country == null || country.isBlank() ? defaultCountry : country).toUpperCase();
        return zones.findByCountryCodeAndActiveTrueOrderByName(c).stream().map(DeliveryZoneController::dto).toList();
    }

    @GetMapping("/admin/delivery-zones")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public List<ZoneDto> all() {
        return zones.findAllByOrderByCountryCodeAscCodeAsc().stream().map(DeliveryZoneController::dto).toList();
    }

    @PostMapping("/admin/delivery-zones")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    @Transactional
    public ZoneDto create(@Valid @RequestBody ZoneRequest r, @AuthenticationPrincipal AuthenticatedUser me) {
        DeliveryZone z = new DeliveryZone();
        z.setCountryCode(r.countryCode().toUpperCase());
        z.setCode(r.code().toUpperCase());
        apply(z, r);
        try {
            zones.saveAndFlush(z);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw ApiException.conflict("DELIVERY_ZONE_EXISTS", "That zone code already exists for the country");
        }
        audit.record(me.id(), "DELIVERY_ZONE_CREATED", "DeliveryZone", z.getId(), Map.of("country", z.getCountryCode(), "code", z.getCode(), "fee", z.getFee().toPlainString()));
        return dto(z);
    }

    @PutMapping("/admin/delivery-zones/{id}")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    @Transactional
    public ZoneDto update(@PathVariable UUID id, @Valid @RequestBody ZoneRequest r, @AuthenticationPrincipal AuthenticatedUser me) {
        DeliveryZone z = zones.findById(id).orElseThrow(() -> ApiException.notFound("Delivery zone"));
        apply(z, r);
        zones.saveAndFlush(z);
        audit.record(me.id(), "DELIVERY_ZONE_UPDATED", "DeliveryZone", z.getId(), Map.of("fee", z.getFee().toPlainString(), "active", z.isActive()));
        return dto(z);
    }

    /** A zone's currency must be a known one with a fee that fits its minor units (RWF has none). */
    private void apply(DeliveryZone z, ZoneRequest r) {
        String currency = r.currency().toUpperCase();
        Integer minor = jdbc.query("SELECT minor_units FROM currencies WHERE code = ?", rs -> rs.next() ? rs.getInt(1) : null, currency);
        if (minor == null) throw ApiException.badRequest("UNKNOWN_CURRENCY", "Unknown currency " + currency);
        if (r.fee().stripTrailingZeros().scale() > minor) throw ApiException.badRequest("INVALID_FEE_PRECISION", currency + " has " + minor + " decimal places");
        z.setName(r.name().strip());
        z.setCurrency(currency);
        z.setFee(r.fee());
        if (r.active() != null) z.setActive(r.active());
    }

    private static ZoneDto dto(DeliveryZone z) {
        return new ZoneDto(z.getId(), z.getCountryCode(), z.getCode(), z.getName(), z.getCurrency(), z.getFee(), z.isActive());
    }
}
