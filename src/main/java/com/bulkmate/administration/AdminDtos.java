package com.bulkmate.administration;

import com.bulkmate.identity.Role;
import com.bulkmate.identity.UserStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AdminDtos {
    private AdminDtos() {}

    public record AdminUserDto(UUID id, String email, String displayName, UserStatus status, boolean emailVerified, Set<Role> roles, Instant createdAt, Instant lastLoginAt) {}

    public record RolesRequest(@NotEmpty Set<Role> roles) {}

    public record ReasonRequest(@Size(max = 300) String reason) {}

    public record SettingRequest(@NotBlank @Size(max = 64) String value) {}

    public record SettingDto(String key, String value, Instant updatedAt) {}

    public record FlagResolution(@NotNull String status) {}

    public record FlagDto(UUID id, UUID userId, UUID groupId, UUID paymentIntentId, String reason, String severity, String status, Instant createdAt) {}

    public record AuditDto(UUID id, UUID actorId, String action, String entityType, String entityId, Map<String, Object> details, Instant createdAt) {}

    public record ProviderToggle(boolean enabled) {}
}
