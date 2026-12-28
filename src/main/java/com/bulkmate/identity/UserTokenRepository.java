package com.bulkmate.identity;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface UserTokenRepository extends JpaRepository<UserToken, UUID> {
    Optional<UserToken> findByTokenHashAndPurpose(String hash, UserToken.Purpose purpose);

    @Modifying
    @Query("update UserToken t set t.usedAt = :now where t.userId = :user and t.purpose = :purpose and t.usedAt is null")
    int invalidateOutstanding(UUID user, UserToken.Purpose purpose, Instant now);
}
