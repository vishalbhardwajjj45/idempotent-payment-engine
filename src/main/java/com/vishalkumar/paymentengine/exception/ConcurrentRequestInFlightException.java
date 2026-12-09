package com.vishalkumar.paymentengine.exception;

public class ConcurrentRequestInFlightException extends RuntimeException {
    public ConcurrentRequestInFlightException(String message) {
        super(message);
    }
}
