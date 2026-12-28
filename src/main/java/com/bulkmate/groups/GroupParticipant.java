package com.bulkmate.groups;

import com.bulkmate.common.domain.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "group_participants")
@Getter
@Setter
public class GroupParticipant extends BaseEntity {
    private UUID groupId;
    private UUID userId;
    private String status = "JOINED";
    private Instant joinedAt;
    private Instant leftAt;
}
