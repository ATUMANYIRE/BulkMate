package com.bulkmate.users;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "user_preferences")
@Getter
@Setter
public class UserPreferences extends BaseEntity {
    private UUID userId;
    private boolean emailNotifications = true;
    private boolean inAppNotifications = true;
    private String preferredCurrency = "USD";
    private String locale = "en";
}
