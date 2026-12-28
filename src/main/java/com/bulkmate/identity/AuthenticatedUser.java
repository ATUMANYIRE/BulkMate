package com.bulkmate.identity;

import java.security.Principal;
import java.util.Set;
import java.util.UUID;

/** The authenticated principal placed in the SecurityContext. Re-read from the database on every request. */
public record AuthenticatedUser(UUID id, String email, Set<Role> roles, boolean emailVerified) implements Principal {
    @Override
    public String getName() {
        return id.toString();
    }

    public boolean isAdmin() {
        return roles.contains(Role.ADMIN) || roles.contains(Role.SUPER_ADMIN);
    }

    public boolean hasRole(Role r) {
        return roles.contains(r);
    }
}
