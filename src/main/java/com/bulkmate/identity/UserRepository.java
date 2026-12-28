package com.bulkmate.identity;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

public interface UserRepository extends JpaRepository<User, UUID>, JpaSpecificationExecutor<User> {
    @Query("select u from User u where lower(u.email) = lower(:email)")
    Optional<User> findByEmail(String email);

    /** Names only: loading whole users would also load their (eager) roles, one extra query per user. */
    interface NameView {
        UUID getId();

        String getDisplayName();
    }

    @Query("select u.id as id, u.displayName as displayName from User u where u.id in :ids")
    java.util.List<NameView> names(java.util.Collection<UUID> ids);

    @Query("select count(u) > 0 from User u join u.roles r where r = com.bulkmate.identity.Role.SUPER_ADMIN")
    boolean superAdminExists();
}
