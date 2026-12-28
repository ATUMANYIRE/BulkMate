package com.bulkmate.common.settings;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "platform_settings")
@Getter
@Setter
public class PlatformSetting {
    @Id
    private String key;
    private String value;
    private String description;
    private UUID updatedBy;
    private Instant updatedAt;
}
