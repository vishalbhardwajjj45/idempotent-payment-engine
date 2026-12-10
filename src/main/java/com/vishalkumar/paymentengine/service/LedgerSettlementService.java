package com.vishalkumar.paymentengine.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vishalkumar.paymentengine.domain.AccountEntity;
import com.vishalkumar.paymentengine.domain.IdempotencyKeyEntity;
import com.vishalkumar.paymentengine.domain.LedgerEntryEntity;
import com.vishalkumar.paymentengine.domain.LedgerTransactionEntity;
import com.vishalkumar.paymentengine.domain.OutboxEventEntity;
import com.vishalkumar.paymentengine.exception.PaymentDomainException;
import com.vishalkumar.paymentengine.model.PaymentResponse;
import com.vishalkumar.paymentengine.model.TransferRequest;
import com.vishalkumar.paymentengine.repository.AccountRepository;
import com.vishalkumar.paymentengine.repository.IdempotencyKeyRepository;
import com.vishalkumar.paymentengine.repository.LedgerEntryRepository;
import com.vishalkumar.paymentengine.repository.LedgerTransactionRepository;
import com.vishalkumar.paymentengine.repository.OutboxEventRepository;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Settles double-entry ledger transfers atomically with:
 *   1. Canonical ascending UUID account ordering (eliminates A->B / B->A lock cycles & deadlocks).
 *   2. JPA @Version Optimistic Concurrency Control with bounded jittered retries.
 *   3. Paired DEBIT (-amount) / CREDIT (+amount) entries enforcing sum == 0.
 */
@Service
public class LedgerSettlementService {

    private static final int MAX_OCC_ATTEMPTS = 80;

    private final AccountRepository accountRepository;
    private final LedgerTransactionRepository txRepository;
    private final LedgerEntryRepository entryRepository;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate requiresNewTx;

    public LedgerSettlementService(
            AccountRepository accountRepository,
            LedgerTransactionRepository txRepository,
            LedgerEntryRepository entryRepository,
            IdempotencyKeyRepository idempotencyKeyRepository,
            OutboxEventRepository outboxEventRepository,
            ObjectMapper objectMapper,
            PlatformTransactionManager txManager
    ) {
        this.accountRepository = accountRepository;
        this.txRepository = txRepository;
        this.entryRepository = entryRepository;
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
        this.requiresNewTx = new TransactionTemplate(txManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public PaymentResponse settleWithOptimisticRetry(
            String idempotencyKey,
            TransferRequest request,
            String gatewayReference
    ) {
        for (int attempt = 1; attempt <= MAX_OCC_ATTEMPTS; attempt++) {
            try {
                return requiresNewTx.execute(status ->
                        executeSingleSettlement(idempotencyKey, request, gatewayReference)
                );
            } catch (OptimisticLockingFailureException ex) {
                if (attempt == MAX_OCC_ATTEMPTS) {
                    throw new PaymentDomainException(409,
                            "Exceeded optimistic concurrency retries after " + MAX_OCC_ATTEMPTS + " attempts");
                }
                backoffBriefly(attempt);
            }
        }
        throw new IllegalStateException("Unreachable settlement retry exit");
    }

    private PaymentResponse executeSingleSettlement(
            String idempotencyKey,
            TransferRequest request,
            String gatewayReference
    ) {
        // Idempotent guard inside the DB transaction (safe for crash-recovery reconciliation)
        Optional<LedgerTransactionEntity> existingTx = txRepository.findByIdempotencyKey(idempotencyKey);
        if (existingTx.isPresent()) {
            LedgerTransactionEntity tx = existingTx.get();
            PaymentResponse existingResponse = new PaymentResponse(
                    tx.getTxId(),
                    tx.getIdempotencyKey(),
                    tx.getSourceAccountId(),
                    tx.getDestinationAccountId(),
                    tx.getAmountMinor(),
                    tx.getCurrency(),
                    tx.getGatewayReference(),
                    tx.getStatus(),
                    true,
                    tx.getCreatedAt()
            );
            completeIdempotencyKey(idempotencyKey, existingResponse);
            return existingResponse;
        }

        UUID srcId = request.sourceAccountId();
        UUID dstId = request.destinationAccountId();

        // Canonical ascending UUID lock/update order eliminates opposing A<->B deadlocks
        UUID firstId = srcId.compareTo(dstId) <= 0 ? srcId : dstId;
        UUID secondId = srcId.compareTo(dstId) <= 0 ? dstId : srcId;

        AccountEntity first = accountRepository.findById(firstId)
                .orElseThrow(() -> new PaymentDomainException(404, "Account not found: " + firstId));
        AccountEntity second = accountRepository.findById(secondId)
                .orElseThrow(() -> new PaymentDomainException(404, "Account not found: " + secondId));

        AccountEntity source = srcId.equals(firstId) ? first : second;
        AccountEntity destination = dstId.equals(firstId) ? first : second;

        if (!source.getCurrency().equals(request.currency()) || !destination.getCurrency().equals(request.currency())) {
            throw new PaymentDomainException(422, "Currency mismatch between account and transfer request");
        }
        if (source.getBalanceMinor() < request.amountMinor()) {
            throw new PaymentDomainException(422, "Insufficient funds in source account " + srcId);
        }

        source.debit(request.amountMinor());
        destination.credit(request.amountMinor());

        // Persist in canonical UUID order so PostgreSQL row locks always follow total order
        accountRepository.saveAndFlush(first);
        accountRepository.saveAndFlush(second);

        UUID txId = UUID.randomUUID();
        LedgerTransactionEntity tx = new LedgerTransactionEntity(
                txId,
                idempotencyKey,
                srcId,
                dstId,
                request.amountMinor(),
                request.currency(),
                gatewayReference,
                "SETTLED"
        );
        txRepository.save(tx);

        LedgerEntryEntity debitEntry = LedgerEntryEntity.debit(txId, srcId, request.amountMinor(), request.currency());
        LedgerEntryEntity creditEntry = LedgerEntryEntity.credit(txId, dstId, request.amountMinor(), request.currency());
        if (debitEntry.getSignedAmountMinor() + creditEntry.getSignedAmountMinor() != 0L) {
            throw new IllegalStateException("Double-entry invariant violated: sum != 0");
        }
        entryRepository.saveAll(List.of(debitEntry, creditEntry));

        PaymentResponse response = new PaymentResponse(
                txId,
                idempotencyKey,
                srcId,
                dstId,
                request.amountMinor(),
                request.currency(),
                gatewayReference,
                "SETTLED",
                false,
                Instant.now()
        );
        enqueueOutboxEvent(txId, idempotencyKey, response);
        completeIdempotencyKey(idempotencyKey, response);
        return response;
    }

    private void enqueueOutboxEvent(UUID txId, String idempotencyKey, PaymentResponse response) {
        try {
            String eventPayload = objectMapper.writeValueAsString(response);
            OutboxEventEntity event = new OutboxEventEntity(
                    UUID.randomUUID(),
                    "PAYMENT",
                    txId,
                    "PAYMENT_SETTLED",
                    idempotencyKey,
                    eventPayload
            );
            outboxEventRepository.save(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize OutboxEventEntity payload", e);
        }
    }

    private void completeIdempotencyKey(String key, PaymentResponse response) {
        IdempotencyKeyEntity idem = idempotencyKeyRepository.findById(key)
                .orElseThrow(() -> new IllegalStateException("Missing idempotency key row: " + key));
        try {
            idem.markCompleted(200, objectMapper.writeValueAsString(response));
            idempotencyKeyRepository.save(idem);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize PaymentResponse", e);
        }
    }

    private static void backoffBriefly(int attempt) {
        try {
            long maxDelayMs = Math.min(40L, 4L + attempt);
            Thread.sleep(ThreadLocalRandom.current().nextLong(2L, maxDelayMs + 1L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
