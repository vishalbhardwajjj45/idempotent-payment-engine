package com.vishalkumar.paymentengine.repository;

import com.vishalkumar.paymentengine.domain.IdempotencyKeyEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKeyEntity, String> {

    @Modifying
    @Query(
            value = """
                    INSERT INTO idempotency_keys
                        (idempotency_key, request_hash, request_payload, status, locked_until, expires_at)
                    VALUES
                        (:key, :hash, :payload, 'PROCESSING', :lockedUntil, :expiresAt)
                    ON CONFLICT (idempotency_key) DO NOTHING
                    """,
            nativeQuery = true
    )
    int tryClaimProcessing(
            @Param("key") String key,
            @Param("hash") String hash,
            @Param("payload") String payload,
            @Param("lockedUntil") Instant lockedUntil,
            @Param("expiresAt") Instant expiresAt
    );

    @Query(
            value = """
                    SELECT * FROM idempotency_keys
                    WHERE status = 'PROCESSING' AND locked_until < :now
                    ORDER BY created_at ASC
                    LIMIT 100
                    """,
            nativeQuery = true
    )
    List<IdempotencyKeyEntity> findStuckProcessingKeys(@Param("now") Instant now);
}
