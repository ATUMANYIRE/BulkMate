package com.bulkmate.identity;

import jakarta.persistence.Column;
import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "users")
@Getter
@Setter
public class User extends BaseEntity {
    private String email;
    private String passwordHash;
    private String displayName;
    private String phone;
    private String countryCode;
    @Enumerated(EnumType.STRING)
    private UserStatus status = UserStatus.ACTIVE;
    private boolean emailVerified;
    private Instant tokensValidAfter;
    private int failedLoginAttempts;
    private Instant lockedUntil;
    private Instant lastLoginAt;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id"))
    @Column(name = "role")
    @Enumerated(EnumType.STRING)
    private Set<Role> roles = EnumSet.noneOf(Role.class);

    public boolean isAdmin() {
        return roles.contains(Role.ADMIN) || roles.contains(Role.SUPER_ADMIN);
    }
}
