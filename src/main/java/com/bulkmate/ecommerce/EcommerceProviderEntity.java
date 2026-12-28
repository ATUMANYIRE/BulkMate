package com.bulkmate.ecommerce;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "ecommerce_providers")
@Getter
@Setter
public class EcommerceProviderEntity {
    @Id
    private String code;
    private String displayName;
    private String integrationMode;
    private boolean requiresCredentials;
    private boolean enabled;
    private String notes;
}
