package com.vishalkumar.paymentengine.controller;

import com.vishalkumar.paymentengine.domain.AccountEntity;
import com.vishalkumar.paymentengine.exception.PaymentDomainException;
import com.vishalkumar.paymentengine.model.AccountResponse;
import com.vishalkumar.paymentengine.model.CreateAccountRequest;
import com.vishalkumar.paymentengine.model.PaymentResponse;
import com.vishalkumar.paymentengine.model.TransferRequest;
import com.vishalkumar.paymentengine.repository.AccountRepository;
import com.vishalkumar.paymentengine.repository.LedgerEntryRepository;
import com.vishalkumar.paymentengine.repository.LedgerTransactionRepository;
import com.vishalkumar.paymentengine.service.OutboxPublisherService;
import com.vishalkumar.paymentengine.service.OutboxPublisherService.PublishBatchResult;
import com.vishalkumar.paymentengine.service.PaymentService;
import com.vishalkumar.paymentengine.service.ReconciliationService;
import com.vishalkumar.paymentengine.service.ReconciliationService.ReconciliationResult;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class PaymentController {

    private final AccountRepository accountRepository;
    private final LedgerEntryRepository entryRepository;
    private final LedgerTransactionRepository txRepository;
    private final PaymentService paymentService;
    private final ReconciliationService reconciliationService;
    private final OutboxPublisherService outboxPublisherService;

    public PaymentController(
            AccountRepository accountRepository,
            LedgerEntryRepository entryRepository,
            LedgerTransactionRepository txRepository,
            PaymentService paymentService,
            ReconciliationService reconciliationService,
            OutboxPublisherService outboxPublisherService
    ) {
        this.accountRepository = accountRepository;
        this.entryRepository = entryRepository;
        this.txRepository = txRepository;
        this.paymentService = paymentService;
        this.reconciliationService = reconciliationService;
        this.outboxPublisherService = outboxPublisherService;
    }

    @PostMapping("/accounts")
    public ResponseEntity<AccountResponse> createAccount(@Valid @RequestBody CreateAccountRequest req) {
        UUID id = req.accountId() != null ? req.accountId() : UUID.randomUUID();
        AccountEntity saved = accountRepository.save(
                new AccountEntity(id, req.ownerName(), req.currency(), req.initialBalanceMinor())
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(saved));
    }

    @GetMapping("/accounts/{accountId}")
    public AccountResponse getAccount(@PathVariable UUID accountId) {
        AccountEntity account = accountRepository.findById(accountId)
                .orElseThrow(() -> new PaymentDomainException(404, "Account not found: " + accountId));
        return toResponse(account);
    }

    @PostMapping("/payments/transfer")
    public ResponseEntity<PaymentResponse> transfer(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody TransferRequest request
    ) {
        PaymentResponse resp = paymentService.processTransfer(idempotencyKey, request);
        return ResponseEntity.ok()
                .header("X-Idempotent-Replay", String.valueOf(resp.idempotentReplay()))
                .body(resp);
    }

    @GetMapping("/ledger/invariant")
    public Map<String, Object> ledgerInvariant() {
        long globalSum = entryRepository.sumAllSignedAmounts();
        long txCount = txRepository.count();
        long entryCount = entryRepository.count();
        return Map.of(
                "globalSignedSumMinor", globalSum,
                "balanced", globalSum == 0L,
                "transactionCount", txCount,
                "entryCount", entryCount
        );
    }

    @PostMapping("/reconcile")
    public ReconciliationResult triggerReconcile() {
        return reconciliationService.reconcileAt(Instant.now());
    }

    @GetMapping("/outbox/stats")
    public Map<String, Long> outboxStats() {
        return Map.of(
                "pending", outboxPublisherService.pendingCount(),
                "published", outboxPublisherService.publishedCount()
        );
    }

    @PostMapping("/outbox/publish")
    public PublishBatchResult triggerOutboxPublish() {
        return outboxPublisherService.publishPendingBatch();
    }

    private static AccountResponse toResponse(AccountEntity e) {
        return new AccountResponse(
                e.getAccountId(),
                e.getOwnerName(),
                e.getCurrency(),
                e.getBalanceMinor(),
                e.getVersion()
        );
    }
}
