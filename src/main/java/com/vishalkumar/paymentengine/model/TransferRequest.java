package com.vishalkumar.paymentengine.model;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.UUID;

public record TransferRequest(
        @NotNull UUID sourceAccountId,
        @NotNull UUID destinationAccountId,
        @Min(1) long amountMinor,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
        Boolean simulateGatewayFailure,
        Boolean simulateCrashBeforeCommit
) {
}
