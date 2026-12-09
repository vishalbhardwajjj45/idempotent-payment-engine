package com.vishalkumar.paymentengine.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vishalkumar.paymentengine.domain.IdempotencyKeyEntity;
import com.vishalkumar.paymentengine.domain.IdempotencyStatus;
import com.vishalkumar.paymentengine.exception.ConcurrentRequestInFlightException;
import com.vishalkumar.paymentengine.exception.IdempotencyMismatchException;
import com.vishalkumar.paymentengine.exception.PaymentDomainException;
import com.vishalkumar.paymentengine.model.PaymentResponse;
import com.vishalkumar.paymentengine.model.TransferRequest;
import com.vishalkumar.paymentengine.repository.IdempotencyKeyRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Optional;

@Service
public class IdempotencyService {

    public sealed interface ClaimOutcome permits ClaimOutcome.Acquired, ClaimOutcome.Replay {
        record Acquired(String requestHash) implements ClaimOutcome {
        }

        record Replay(PaymentResponse response) implements ClaimOutcome {
        }
    }

    private final IdempotencyKeyRepository repository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate requiresNewTx;
    private final long ttlHours;
    private final long lockSeconds;

    public IdempotencyService(
            IdempotencyKeyRepository repository,
            ObjectMapper objectMapper,
            PlatformTransactionManager txManager,
            @Value("${payment.idempotency.ttl-hours:24}") long ttlHours,
            @Value("${payment.idempotency.processing-lock-seconds:15}") long lockSeconds
    ) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.requiresNewTx = new TransactionTemplate(txManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.ttlHours = ttlHours;
        this.lockSeconds = lockSeconds;
    }

    public ClaimOutcome claimOrReplay(String key, TransferRequest request) {
        String hash = computeRequestHash(request);
        String payloadJson = serialize(request);

        return requiresNewTx.execute(status -> {
            Instant now = Instant.now();
            int inserted = repository.tryClaimProcessing(
                    key,
                    hash,
                    payloadJson,
                    now.plus(lockSeconds, ChronoUnit.SECONDS),
                    now.plus(ttlHours, ChronoUnit.HOURS)
            );
            if (inserted == 1) {
                return new ClaimOutcome.Acquired(hash);
            }

            IdempotencyKeyEntity existing = repository.findById(key)
                    .orElseThrow(() -> new ConcurrentRequestInFlightException(
                            "Idempotency key state unavailable for " + key));

            if (!existing.getRequestHash().equals(hash)) {
                throw new IdempotencyMismatchException(
                        "Idempotency-Key '" + key + "' was already used with a different transfer payload");
            }

            if (existing.getStatus() == IdempotencyStatus.COMPLETED) {
                PaymentResponse cached = deserializeResponse(existing.getResponsePayload());
                return new ClaimOutcome.Replay(cached.asReplay());
            }

            if (existing.getStatus() == IdempotencyStatus.FAILED) {
                int code = existing.getHttpStatus() != null ? existing.getHttpStatus() : 502;
                throw new PaymentDomainException(code, existing.getResponsePayload());
            }

            throw new ConcurrentRequestInFlightException(
                    "Payment with Idempotency-Key '" + key + "' is currently PROCESSING");
        });
    }

    public void markFailed(String key, int httpStatus, String errorMessage) {
        requiresNewTx.executeWithoutResult(status ->
                repository.findById(key).ifPresent(entity -> {
                    if (entity.getStatus() == IdempotencyStatus.PROCESSING) {
                        entity.markFailed(httpStatus, errorMessage);
                        repository.save(entity);
                    }
                })
        );
    }

    public Optional<PaymentResponse> findCompletedResponse(String key) {
        return repository.findById(key)
                .filter(e -> e.getStatus() == IdempotencyStatus.COMPLETED && e.getResponsePayload() != null)
                .map(e -> deserializeResponse(e.getResponsePayload()));
    }

    public String computeRequestHash(TransferRequest req) {
        String canonical = req.sourceAccountId() + "|" + req.destinationAccountId()
                + "|" + req.amountMinor() + "|" + req.currency();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String serialize(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Serialization failed", e);
        }
    }

    private PaymentResponse deserializeResponse(String json) {
        try {
            return objectMapper.readValue(json, PaymentResponse.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize cached PaymentResponse", e);
        }
    }
}
