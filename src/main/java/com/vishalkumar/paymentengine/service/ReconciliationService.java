package com.vishalkumar.paymentengine.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vishalkumar.paymentengine.domain.IdempotencyKeyEntity;
import com.vishalkumar.paymentengine.model.TransferRequest;
import com.vishalkumar.paymentengine.repository.IdempotencyKeyRepository;
import com.vishalkumar.paymentengine.service.BankGatewayClient.GatewaySettlement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Crash-recovery reconciliation job scanning idempotency_keys stuck in PROCESSING past locked_until.
 * Reconciles against BankGatewayClient to either settle the missed double-entry transaction or mark FAILED.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    public record ReconciliationResult(int scanned, int settled, int markedFailed) {
    }

    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final BankGatewayClient bankGatewayClient;
    private final LedgerSettlementService settlementService;
    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    public ReconciliationService(
            IdempotencyKeyRepository idempotencyKeyRepository,
            BankGatewayClient bankGatewayClient,
            LedgerSettlementService settlementService,
            IdempotencyService idempotencyService,
            ObjectMapper objectMapper
    ) {
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.bankGatewayClient = bankGatewayClient;
        this.settlementService = settlementService;
        this.idempotencyService = idempotencyService;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${payment.reconciliation.fixed-delay-ms:10000}")
    public ReconciliationResult reconcileExpiredProcessingKeys() {
        return reconcileAt(Instant.now());
    }

    public ReconciliationResult reconcileAt(Instant cutoff) {
        List<IdempotencyKeyEntity> stuck = idempotencyKeyRepository.findStuckProcessingKeys(cutoff);
        int settled = 0;
        int failed = 0;

        for (IdempotencyKeyEntity entity : stuck) {
            String key = entity.getIdempotencyKey();
            Optional<GatewaySettlement> gwOpt = bankGatewayClient.lookupByIdempotencyKey(key);
            if (gwOpt.isPresent()) {
                TransferRequest req = deserializeRequest(entity.getRequestPayload());
                settlementService.settleWithOptimisticRetry(key, req, gwOpt.get().gatewayReference());
                settled++;
                log.info("Reconciled stuck PROCESSING key={} via gatewayRef={}", key, gwOpt.get().gatewayReference());
            } else {
                idempotencyService.markFailed(key, 504, "Reconciliation timeout: gateway never settled");
                failed++;
                log.info("Marked abandoned PROCESSING key={} as FAILED", key);
            }
        }
        return new ReconciliationResult(stuck.size(), settled, failed);
    }

    private TransferRequest deserializeRequest(String json) {
        try {
            return objectMapper.readValue(json, TransferRequest.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt request_payload in idempotency_keys", e);
        }
    }
}
