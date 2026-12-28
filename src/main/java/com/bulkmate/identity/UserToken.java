package com.bulkmate.identity;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "user_tokens")
@Getter
@Setter
public class UserToken extends BaseEntity {
    public enum Purpose { PASSWORD_RESET, EMAIL_VERIFICATION }

    private UUID userId;
    @Enumerated(EnumType.STRING)
    private Purpose purpose;
    private String tokenHash;
    private Instant expiresAt;
    private Instant usedAt;
}
