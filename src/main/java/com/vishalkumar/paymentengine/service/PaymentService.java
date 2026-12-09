package com.vishalkumar.paymentengine.service;

import com.vishalkumar.paymentengine.exception.PaymentDomainException;
import com.vishalkumar.paymentengine.model.PaymentResponse;
import com.vishalkumar.paymentengine.model.TransferRequest;
import com.vishalkumar.paymentengine.service.BankGatewayClient.GatewaySettlement;
import com.vishalkumar.paymentengine.service.IdempotencyService.ClaimOutcome;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private final IdempotencyService idempotencyService;
    private final BankGatewayClient bankGatewayClient;
    private final LedgerSettlementService settlementService;

    public PaymentService(
            IdempotencyService idempotencyService,
            BankGatewayClient bankGatewayClient,
            LedgerSettlementService settlementService
    ) {
        this.idempotencyService = idempotencyService;
        this.bankGatewayClient = bankGatewayClient;
        this.settlementService = settlementService;
    }

    public PaymentResponse processTransfer(String idempotencyKey, TransferRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new PaymentDomainException(400, "Idempotency-Key header is required");
        }
        if (request.sourceAccountId().equals(request.destinationAccountId())) {
            throw new PaymentDomainException(422, "sourceAccountId and destinationAccountId must differ");
        }

        ClaimOutcome claim = idempotencyService.claimOrReplay(idempotencyKey, request);
        if (claim instanceof ClaimOutcome.Replay replay) {
            return replay.response();
        }

        try {
            GatewaySettlement gw = bankGatewayClient.authorizeAndCapture(
                    idempotencyKey,
                    request.amountMinor(),
                    request.currency(),
                    Boolean.TRUE.equals(request.simulateGatewayFailure())
            );

            if (Boolean.TRUE.equals(request.simulateCrashBeforeCommit())) {
                // Intentionally leave idempotency_keys in PROCESSING to test crash recovery reconciliation
                throw new PaymentDomainException(503,
                        "Simulated worker crash after downstream gateway capture (key left PROCESSING)");
            }

            return settlementService.settleWithOptimisticRetry(idempotencyKey, request, gw.gatewayReference());
        } catch (PaymentDomainException ex) {
            if (ex.getStatusCode() != 503 && ex.getStatusCode() != 409) {
                idempotencyService.markFailed(idempotencyKey, ex.getStatusCode(), ex.getMessage());
            }
            throw ex;
        }
    }
}
