package com.vishalkumar.paymentengine.repository;

import com.vishalkumar.paymentengine.domain.OutboxEventEntity;
import com.vishalkumar.paymentengine.domain.OutboxStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, UUID> {

    @Query(
            value = """
                    SELECT * FROM outbox_events
                    WHERE status = 'PENDING'
                    ORDER BY created_at ASC
                    LIMIT 50
                    FOR UPDATE SKIP LOCKED
                    """,
            nativeQuery = true
    )
    List<OutboxEventEntity> claimPendingBatch();

    long countByStatus(OutboxStatus status);

    Optional<OutboxEventEntity> findByIdempotencyKey(String idempotencyKey);
}
