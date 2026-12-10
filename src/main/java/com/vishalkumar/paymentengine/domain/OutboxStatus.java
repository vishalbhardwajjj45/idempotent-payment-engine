package com.vishalkumar.paymentengine.domain;

public enum OutboxStatus {
    PENDING,
    PUBLISHED,
    DEAD_LETTER
}
