package com.vishalkumar.paymentengine.model;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.util.UUID;

public record CreateAccountRequest(
        UUID accountId,
        @NotBlank String ownerName,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
        @Min(0) long initialBalanceMinor
) {
}
