package com.vishalkumar.paymentengine.model;

import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(
        UUID txId,
        String idempotencyKey,
        UUID sourceAccountId,
        UUID destinationAccountId,
        long amountMinor,
        String currency,
        String gatewayReference,
        String status,
        boolean idempotentReplay,
        Instant settledAt
) {
    public PaymentResponse asReplay() {
        return new PaymentResponse(
                txId,
                idempotencyKey,
                sourceAccountId,
                destinationAccountId,
                amountMinor,
                currency,
                gatewayReference,
                status,
                true,
                settledAt
        );
    }
}
