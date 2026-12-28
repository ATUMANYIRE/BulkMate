package com.bulkmate.common.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/** Application-assigned UUID ids plus optimistic locking. A null version means "new", so save() inserts. */
@MappedSuperclass
@Getter
@Setter
public abstract class BaseEntity {
    @Id
    private UUID id = UUID.randomUUID();

    @Version
    private Long version;

    @CreationTimestamp
    @Column(updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    private Instant updatedAt;

    @Override
    public boolean equals(Object o) {
        return this == o || (o != null && getClass() == o.getClass() && Objects.equals(id, ((BaseEntity) o).id));
    }

    @Override
    public int hashCode() {
        return Objects.hash(getClass(), id);
    }
}
