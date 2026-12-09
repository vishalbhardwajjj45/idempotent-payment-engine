package com.vishalkumar.paymentengine.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(IdempotencyMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleMismatch(IdempotencyMismatchException ex) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(Map.of(
                "error", "idempotency_payload_mismatch",
                "message", ex.getMessage()
        ));
    }

    @ExceptionHandler(ConcurrentRequestInFlightException.class)
    public ResponseEntity<Map<String, Object>> handleInFlight(ConcurrentRequestInFlightException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header("Retry-After", "1")
                .body(Map.of(
                        "error", "request_in_flight",
                        "message", ex.getMessage()
                ));
    }

    @ExceptionHandler(PaymentDomainException.class)
    public ResponseEntity<Map<String, Object>> handleDomain(PaymentDomainException ex) {
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of(
                "error", "payment_rejected",
                "message", ex.getMessage()
        ));
    }

    @ExceptionHandler({MissingRequestHeaderException.class, MethodArgumentNotValidException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of(
                "error", "invalid_request",
                "message", ex.getMessage()
        ));
    }
}
