package com.vishalkumar.paymentengine.exception;

public class PaymentDomainException extends RuntimeException {
    private final int statusCode;

    public PaymentDomainException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}
