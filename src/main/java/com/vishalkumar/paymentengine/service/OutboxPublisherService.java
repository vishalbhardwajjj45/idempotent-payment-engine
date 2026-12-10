package com.vishalkumar.paymentengine.service;

import com.vishalkumar.paymentengine.domain.OutboxEventEntity;
import com.vishalkumar.paymentengine.domain.OutboxStatus;
import com.vishalkumar.paymentengine.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Polls PENDING outbox events using PostgreSQL FOR UPDATE SKIP LOCKED
 * so horizontal worker replicas never double-publish or block each other.
 */
@Service
public class OutboxPublisherService {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisherService.class);
    private static final int MAX_PUBLISH_ATTEMPTS = 5;

    public record PublishBatchResult(int claimed, int published, int failed) {
    }

    private final OutboxEventRepository outboxRepository;
    private final OutboxEventBus eventBus;

    public OutboxPublisherService(OutboxEventRepository outboxRepository, OutboxEventBus eventBus) {
        this.outboxRepository = outboxRepository;
        this.eventBus = eventBus;
    }

    @Scheduled(fixedDelayString = "${payment.outbox.fixed-delay-ms:2000}")
    @Transactional
    public PublishBatchResult publishPendingBatch() {
        List<OutboxEventEntity> batch = outboxRepository.claimPendingBatch();
        int published = 0;
        int failed = 0;

        for (OutboxEventEntity event : batch) {
            try {
                eventBus.publish(event);
                event.markPublished();
                published++;
            } catch (Exception ex) {
                event.recordFailure(MAX_PUBLISH_ATTEMPTS);
                failed++;
                log.warn("Failed publishing outbox eventId={} attempt={}",
                        event.getEventId(), event.getAttemptCount(), ex);
            }
        }
        if (!batch.isEmpty()) {
            outboxRepository.saveAll(batch);
        }
        return new PublishBatchResult(batch.size(), published, failed);
    }

    public long pendingCount() {
        return outboxRepository.countByStatus(OutboxStatus.PENDING);
    }

    public long publishedCount() {
        return outboxRepository.countByStatus(OutboxStatus.PUBLISHED);
    }
}
