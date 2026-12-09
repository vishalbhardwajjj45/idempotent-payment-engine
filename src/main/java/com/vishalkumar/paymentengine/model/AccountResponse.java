package com.vishalkumar.paymentengine.model;

import java.util.UUID;

public record AccountResponse(
        UUID accountId,
        String ownerName,
        String currency,
        long balanceMinor,
        long version
) {
}
