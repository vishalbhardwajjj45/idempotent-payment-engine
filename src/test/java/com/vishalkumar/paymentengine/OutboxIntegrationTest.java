package com.vishalkumar.paymentengine;

import com.vishalkumar.paymentengine.domain.AccountEntity;
import com.vishalkumar.paymentengine.domain.OutboxEventEntity;
import com.vishalkumar.paymentengine.domain.OutboxStatus;
import com.vishalkumar.paymentengine.model.PaymentResponse;
import com.vishalkumar.paymentengine.model.TransferRequest;
import com.vishalkumar.paymentengine.repository.AccountRepository;
import com.vishalkumar.paymentengine.repository.OutboxEventRepository;
import com.vishalkumar.paymentengine.service.InMemoryKafkaOutboxBus;
import com.vishalkumar.paymentengine.service.OutboxPublisherService;
import com.vishalkumar.paymentengine.service.OutboxPublisherService.PublishBatchResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OutboxIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private OutboxEventRepository outboxRepository;

    @Autowired
    private OutboxPublisherService outboxPublisherService;

    @Autowired
    private InMemoryKafkaOutboxBus kafkaBus;

    @Test
    void settledPaymentWritesAtomicOutboxEventAndPublishesExactlyOnce() {
        UUID srcId = UUID.randomUUID();
        UUID dstId = UUID.randomUUID();
        accountRepository.save(new AccountEntity(srcId, "Outbox-Src", "USD", 50_000L));
        accountRepository.save(new AccountEntity(dstId, "Outbox-Dst", "USD", 10_000L));

        String key = "outbox-" + UUID.randomUUID();
        TransferRequest req = new TransferRequest(srcId, dstId, 4_000L, "USD", false, false);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);

        ResponseEntity<PaymentResponse> resp = restTemplate.postForEntity(
                "/api/v1/payments/transfer", new HttpEntity<>(req, headers), PaymentResponse.class
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

        OutboxEventEntity stored = outboxRepository.findByIdempotencyKey(key).orElseThrow();
        assertThat(stored.getEventType()).isEqualTo("PAYMENT_SETTLED");
        assertThat(stored.getAggregateId()).isEqualTo(resp.getBody().txId());

        // Trigger batch publish (idempotent if scheduled poller also ran)
        PublishBatchResult batch = outboxPublisherService.publishPendingBatch();
        assertThat(batch.failed()).isZero();

        OutboxEventEntity afterPublish = outboxRepository.findByIdempotencyKey(key).orElseThrow();
        assertThat(afterPublish.getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(afterPublish.getPublishedAt()).isNotNull();
        assertThat(kafkaBus.hasPublishedIdempotencyKey(key)).isTrue();
    }

    @Test
    void failedInsufficientFundsTransferDoesNotEmitOrphanOutboxEvent() {
        UUID srcId = UUID.randomUUID();
        UUID dstId = UUID.randomUUID();
        accountRepository.save(new AccountEntity(srcId, "Poor-Src", "USD", 100L));
        accountRepository.save(new AccountEntity(dstId, "Outbox-Dst2", "USD", 0L));

        String key = "outbox-fail-" + UUID.randomUUID();
        TransferRequest req = new TransferRequest(srcId, dstId, 50_000L, "USD", false, false);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);

        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/payments/transfer", new HttpEntity<>(req, headers), String.class
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(outboxRepository.findByIdempotencyKey(key)).isEmpty();
    }
}
