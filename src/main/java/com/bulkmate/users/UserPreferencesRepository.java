package com.bulkmate.users;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface UserPreferencesRepository extends JpaRepository<UserPreferences, UUID> {
    Optional<UserPreferences> findByUserId(UUID userId);

    /** Race-safe default row: concurrent first-time callers (request thread + async notification handlers) must not collide on the unique user_id. */
    @Transactional
    @Modifying
    @Query(value = "INSERT INTO user_preferences (id, user_id, email_notifications, in_app_notifications, preferred_currency, locale, version, created_at, updated_at) "
            + "VALUES (:id, :userId, true, true, 'USD', 'en', 0, now(), now()) ON CONFLICT (user_id) DO NOTHING", nativeQuery = true)
    int insertDefault(UUID id, UUID userId);
}
