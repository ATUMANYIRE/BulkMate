package com.bulkmate.users;

import jakarta.persistence.Column;
import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "addresses")
@Getter
@Setter
public class Address extends BaseEntity {
    private UUID userId;
    private String label;
    private String recipientName;
    private String line1;
    private String line2;
    private String city;
    private String region;
    private String postalCode;
    private String countryCode;
    private String phone;
    @Column(name = "is_default")
    private boolean defaultAddress;
}
