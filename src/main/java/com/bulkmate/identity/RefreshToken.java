package com.bulkmate.identity;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "refresh_tokens")
@Getter
@Setter
public class RefreshToken extends BaseEntity {
    private UUID userId;
    private UUID familyId;
    private String tokenHash;
    private Instant expiresAt;
    private Instant revokedAt;
    private UUID replacedBy;
    private String userAgent;
    private String ipAddress;
    /** The session that created this token passed a second factor; refreshed access tokens inherit it. */
    private boolean mfaVerified;
}
