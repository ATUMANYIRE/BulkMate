package com.bulkmate.administration;

import com.bulkmate.administration.AdminDtos.*;
import com.bulkmate.catalog.Category;
import com.bulkmate.catalog.CatalogDtos.CategoryDto;
import com.bulkmate.catalog.CatalogDtos.CategoryRequest;
import com.bulkmate.catalog.CategoryRepository;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.audit.AuditLog;
import com.bulkmate.common.audit.AuditLogRepository;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.settings.PlatformSettingsService;
import com.bulkmate.ecommerce.EcommerceProviderEntity;
import com.bulkmate.ecommerce.EcommerceProviderRepository;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.identity.RefreshTokenRepository;
import com.bulkmate.identity.Role;
import com.bulkmate.identity.User;
import com.bulkmate.identity.UserRepository;
import com.bulkmate.identity.UserStatus;
import jakarta.persistence.criteria.Predicate;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Platform administration. Every mutation is audit-logged with the acting admin. */
@Service
@RequiredArgsConstructor
public class AdminService {
    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final CategoryRepository categories;
    private final EcommerceProviderRepository providers;
    private final PlatformSettingsService settings;
    private final FraudFlagRepository flags;
    private final AuditLogRepository auditLogs;
    private final AuditService audit;
    private final Clock clock;

    // ---- users ----------------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<AdminUserDto> users(String q, UserStatus status, Pageable p) {
        return PageResponse.of(users.findAll((root, query, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            if (q != null && !q.isBlank()) {
                String like = "%" + q.trim().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                ps.add(cb.or(cb.like(cb.lower(root.get("email")), like, '\\'), cb.like(cb.lower(root.get("displayName")), like, '\\')));
            }
            if (status != null) ps.add(cb.equal(root.get("status"), status));
            return cb.and(ps.toArray(new Predicate[0]));
        }, p), AdminService::dto);
    }

    @Transactional
    public AdminUserDto setStatus(AuthenticatedUser admin, UUID id, UserStatus status, String reason) {
        User u = users.findById(id).orElseThrow(() -> ApiException.notFound("User"));
        if (u.getId().equals(admin.id())) throw ApiException.conflict("CANNOT_MODIFY_SELF", "You cannot change your own status");
        if (u.getRoles().contains(Role.SUPER_ADMIN) && !admin.hasRole(Role.SUPER_ADMIN)) throw ApiException.forbidden("Only a super admin can change a super admin");
        u.setStatus(status);
        if (status != UserStatus.ACTIVE) {                       // cut off every session immediately
            Instant now = Instant.now(clock);
            u.setTokensValidAfter(now);
            refreshTokens.revokeAllForUser(id, now);
        }
        audit.record(admin.id(), "USER_" + status, "User", id, Map.of("reason", reason == null ? "" : reason));
        return dto(u);
    }

    @Transactional
    public AdminUserDto setRoles(AuthenticatedUser admin, UUID id, java.util.Set<Role> roles) {
        User u = users.findById(id).orElseThrow(() -> ApiException.notFound("User"));
        boolean touchesAdmin = roles.contains(Role.ADMIN) || roles.contains(Role.SUPER_ADMIN) || u.getRoles().contains(Role.ADMIN) || u.getRoles().contains(Role.SUPER_ADMIN);
        if (touchesAdmin && !admin.hasRole(Role.SUPER_ADMIN)) throw ApiException.forbidden("Only a super admin can grant or remove administrator roles");
        if (u.getId().equals(admin.id())) throw ApiException.conflict("CANNOT_MODIFY_SELF", "You cannot change your own roles");
        if (!roles.contains(Role.CUSTOMER)) roles = EnumSet.copyOf(java.util.stream.Stream.concat(roles.stream(), java.util.stream.Stream.of(Role.CUSTOMER)).toList());
        u.getRoles().clear();
        u.getRoles().addAll(roles);
        audit.record(admin.id(), "USER_ROLES_CHANGED", "User", id, Map.of("roles", roles.stream().map(Enum::name).sorted().toList()));
        return dto(u);
    }

    // ---- categories / providers / settings ------------------------------------------------------------------------------

    @Transactional
    public CategoryDto createCategory(AuthenticatedUser admin, CategoryRequest r) {
        if (categories.findFirstByNameIgnoreCase(r.name().trim()).isPresent()) throw ApiException.conflict("CATEGORY_EXISTS", "A category with this name already exists");
        if (r.parentId() != null) categories.findById(r.parentId()).orElseThrow(() -> ApiException.notFound("Parent category"));
        Category c = new Category();
        c.setName(r.name().trim());
        c.setSlug(uniqueSlug(r.name()));
        c.setParentId(r.parentId());
        categories.save(c);
        audit.record(admin.id(), "CATEGORY_CREATED", "Category", c.getId(), Map.of("name", c.getName()));
        return new CategoryDto(c.getId(), c.getName(), c.getSlug(), c.getParentId());
    }

    @Transactional
    public CategoryDto updateCategory(AuthenticatedUser admin, UUID id, CategoryRequest r) {
        Category c = categories.findById(id).orElseThrow(() -> ApiException.notFound("Category"));
        if (r.parentId() != null && r.parentId().equals(id)) throw ApiException.badRequest("INVALID_PARENT", "A category cannot be its own parent");
        c.setName(r.name().trim());
        c.setParentId(r.parentId());
        audit.record(admin.id(), "CATEGORY_UPDATED", "Category", id, Map.of("name", c.getName()));
        return new CategoryDto(c.getId(), c.getName(), c.getSlug(), c.getParentId());
    }

    @Transactional
    public void deleteCategory(AuthenticatedUser admin, UUID id) {
        Category c = categories.findById(id).orElseThrow(() -> ApiException.notFound("Category"));
        if (categories.existsByParentId(id)) throw ApiException.conflict("CATEGORY_HAS_CHILDREN", "Delete or move the child categories first");
        try {
            categories.delete(c);
            categories.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw ApiException.conflict("CATEGORY_IN_USE", "Products still use this category");
        }
        audit.record(admin.id(), "CATEGORY_DELETED", "Category", id, Map.of());
    }

    @Transactional
    public EcommerceProviderEntity toggleProvider(AuthenticatedUser admin, String code, boolean enabled) {
        EcommerceProviderEntity p = providers.findById(code.toUpperCase()).orElseThrow(() -> ApiException.notFound("Provider"));
        p.setEnabled(enabled);
        audit.record(admin.id(), enabled ? "PROVIDER_ENABLED" : "PROVIDER_DISABLED", "EcommerceProvider", p.getCode(), Map.of());
        return p;
    }

    @Transactional(readOnly = true)
    public List<SettingDto> settings() {
        return settings.all().stream().map(s -> new SettingDto(s.getKey(), s.getValue(), s.getUpdatedAt())).toList();
    }

    @Transactional
    public SettingDto updateSetting(AuthenticatedUser admin, String key, String value) {
        var s = settings.update(key, value, admin.id());
        audit.record(admin.id(), "SETTING_CHANGED", "PlatformSetting", key, Map.of("value", value));
        return new SettingDto(s.getKey(), s.getValue(), s.getUpdatedAt());
    }

    // ---- fraud / audit --------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<FlagDto> flags(String status, Pageable p) {
        return PageResponse.of(status == null ? flags.findAll(p) : flags.findByStatus(status, p), AdminService::dto);
    }

    @Transactional
    public FlagDto resolveFlag(AuthenticatedUser admin, UUID id, String status) {
        if (!status.equals("CLEARED") && !status.equals("CONFIRMED")) throw ApiException.badRequest("INVALID_STATUS", "status must be CLEARED or CONFIRMED");
        FraudFlag f = flags.findById(id).orElseThrow(() -> ApiException.notFound("Fraud flag"));
        if (!f.getStatus().equals("OPEN")) throw ApiException.conflict("FLAG_RESOLVED", "Flag is already " + f.getStatus());
        f.setStatus(status);
        f.setResolvedBy(admin.id());
        f.setResolvedAt(Instant.now(clock));
        audit.record(admin.id(), "FRAUD_FLAG_" + status, "FraudFlag", id, Map.of());
        return dto(f);
    }

    @Transactional(readOnly = true)
    public PageResponse<AuditDto> auditLogs(String action, UUID actor, String entityType, Pageable p) {
        return PageResponse.of(auditLogs.findAll((root, q, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            if (action != null) ps.add(cb.equal(root.get("action"), action));
            if (actor != null) ps.add(cb.equal(root.get("actorId"), actor));
            if (entityType != null) ps.add(cb.equal(root.get("entityType"), entityType));
            return cb.and(ps.toArray(new Predicate[0]));
        }, p), a -> new AuditDto(a.getId(), a.getActorId(), a.getAction(), a.getEntityType(), a.getEntityId(), a.getDetails(), a.getCreatedAt()));
    }

    // ---- mapping --------------------------------------------------------------------------------------------------------

    static AdminUserDto dto(User u) {
        return new AdminUserDto(u.getId(), u.getEmail(), u.getDisplayName(), u.getStatus(), u.isEmailVerified(), EnumSet.copyOf(u.getRoles().isEmpty() ? EnumSet.of(Role.CUSTOMER) : u.getRoles()),
                u.getCreatedAt(), u.getLastLoginAt());
    }

    static FlagDto dto(FraudFlag f) {
        return new FlagDto(f.getId(), f.getUserId(), f.getGroupId(), f.getPaymentIntentId(), f.getReason(), f.getSeverity(), f.getStatus(), f.getCreatedAt());
    }

    private String uniqueSlug(String name) {
        String base = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (base.isBlank()) base = "category";
        String slug = base;
        for (int i = 2; categories.existsBySlug(slug); i++) slug = base + "-" + i;
        return slug;
    }
}
