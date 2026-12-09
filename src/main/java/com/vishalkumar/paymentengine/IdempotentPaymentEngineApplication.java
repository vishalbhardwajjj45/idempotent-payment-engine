package com.vishalkumar.paymentengine;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class IdempotentPaymentEngineApplication {

    public static void main(String[] args) {
        SpringApplication.run(IdempotentPaymentEngineApplication.class, args);
    }
}
