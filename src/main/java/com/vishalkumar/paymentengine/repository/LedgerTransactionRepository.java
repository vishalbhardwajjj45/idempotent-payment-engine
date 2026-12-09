package com.vishalkumar.paymentengine.repository;

import com.vishalkumar.paymentengine.domain.LedgerTransactionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface LedgerTransactionRepository extends JpaRepository<LedgerTransactionEntity, UUID> {

    Optional<LedgerTransactionEntity> findByIdempotencyKey(String idempotencyKey);
}
