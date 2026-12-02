package com.shoppingagent.auth;

import com.shoppingagent.shared.entity.EmailVerification;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Optional;

@Repository
public interface EmailVerificationRepository extends JpaRepository<EmailVerification, Long> {

    Optional<EmailVerification> findTopByEmailAndTypeAndIsUsedFalseOrderByCreatedAtDesc(String email, String type);

    void deleteAllByEmail(String email);

    @Modifying
    @Query("DELETE FROM EmailVerification e WHERE e.expiresAt < :cutoff OR (e.isUsed = true AND e.createdAt < :cutoff)")
    int deleteExpiredOrUsedBefore(@Param("cutoff") LocalDateTime cutoff);
}
