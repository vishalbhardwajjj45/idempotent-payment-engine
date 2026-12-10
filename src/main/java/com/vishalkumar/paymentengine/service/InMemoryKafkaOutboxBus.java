package com.vishalkumar.paymentengine.service;

import com.vishalkumar.paymentengine.domain.OutboxEventEntity;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe simulated Kafka topic sink for local Docker & CI execution.
 * Stores delivered event IDs so consumers/tests can verify at-least-once / deduplicated delivery.
 */
@Component
public class InMemoryKafkaOutboxBus implements OutboxEventBus {

    public record PublishedMessage(UUID eventId, String eventType, String idempotencyKey, String payload) {
    }

    private final Set<UUID> deliveredIds = ConcurrentHashMap.newKeySet();
    private final List<PublishedMessage> topicLog = new CopyOnWriteArrayList<>();

    @Override
    public void publish(OutboxEventEntity event) {
        if (deliveredIds.add(event.getEventId())) {
            topicLog.add(new PublishedMessage(
                    event.getEventId(),
                    event.getEventType(),
                    event.getIdempotencyKey(),
                    event.getPayload()
            ));
        }
    }

    public List<PublishedMessage> getPublishedMessages() {
        return List.copyOf(topicLog);
    }

    public boolean hasPublishedIdempotencyKey(String idempotencyKey) {
        return topicLog.stream().anyMatch(m -> m.idempotencyKey().equals(idempotencyKey));
    }
}
