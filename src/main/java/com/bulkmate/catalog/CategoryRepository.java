package com.bulkmate.catalog;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CategoryRepository extends JpaRepository<Category, UUID> {
    Optional<Category> findFirstByNameIgnoreCase(String name);

    boolean existsBySlug(String slug);

    boolean existsByParentId(UUID parentId);
}
