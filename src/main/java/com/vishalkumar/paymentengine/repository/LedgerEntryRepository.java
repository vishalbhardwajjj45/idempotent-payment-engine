package com.vishalkumar.paymentengine.repository;

import com.vishalkumar.paymentengine.domain.LedgerEntryEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntryEntity, Long> {

    List<LedgerEntryEntity> findByTxId(UUID txId);

    @Query("SELECT COALESCE(SUM(e.signedAmountMinor), 0) FROM LedgerEntryEntity e")
    long sumAllSignedAmounts();
}
