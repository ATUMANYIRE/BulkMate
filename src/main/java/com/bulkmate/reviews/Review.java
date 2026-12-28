package com.bulkmate.reviews;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "reviews")
@Getter
@Setter
public class Review extends BaseEntity {
    private UUID orderId;
    private UUID reviewerId;
    private UUID supplierId;
    private int rating;
    private String comment;
}
