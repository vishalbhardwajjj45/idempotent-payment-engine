package com.vishalkumar.paymentengine.service;

import com.vishalkumar.paymentengine.exception.PaymentDomainException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Simulated flaky downstream bank/clearing gateway.
 * Stores settled gateway transactions by idempotencyKey so crash-recovery reconciliation
 * can verify whether an interrupted payment actually cleared downstream.
 */
@Service
public class BankGatewayClient {

    public record GatewaySettlement(String gatewayReference, long amountMinor, String currency) {
    }

    private final double transientFailureRate;
    private final ConcurrentHashMap<String, GatewaySettlement> settledByKey = new ConcurrentHashMap<>();

    public BankGatewayClient(
            @Value("${payment.gateway.transient-failure-rate:0.0}") double transientFailureRate
    ) {
        this.transientFailureRate = transientFailureRate;
    }

    public GatewaySettlement authorizeAndCapture(
            String idempotencyKey,
            long amountMinor,
            String currency,
            boolean forceFailure
    ) {
        GatewaySettlement existing = settledByKey.get(idempotencyKey);
        if (existing != null) {
            return existing;
        }

        if (forceFailure || (transientFailureRate > 0.0 && ThreadLocalRandom.current().nextDouble() < transientFailureRate)) {
            throw new PaymentDomainException(502, "Downstream bank gateway transient timeout/502");
        }

        GatewaySettlement created = new GatewaySettlement(
                "gw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                amountMinor,
                currency
        );
        GatewaySettlement raced = settledByKey.putIfAbsent(idempotencyKey, created);
        return raced != null ? raced : created;
    }

    public Optional<GatewaySettlement> lookupByIdempotencyKey(String idempotencyKey) {
        return Optional.ofNullable(settledByKey.get(idempotencyKey));
    }

    public int settledCount() {
        return settledByKey.size();
    }
}
