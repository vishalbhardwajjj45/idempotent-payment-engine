package com.vishalkumar.paymentengine.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "ledger_entries")
public class LedgerEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "entry_id")
    private Long entryId;

    @Column(name = "tx_id", nullable = false)
    private UUID txId;

    @Column(name = "account_id", nullable = false)
    private UUID accountId;

    @Column(name = "direction", nullable = false, length = 6)
    private String direction;

    @Column(name = "signed_amount_minor", nullable = false)
    private long signedAmountMinor;

    @Column(name = "currency", nullable = false, length = 3, columnDefinition = "bpchar(3)")
    private String currency;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected LedgerEntryEntity() {
    }

    public static LedgerEntryEntity debit(UUID txId, UUID accountId, long amountMinor, String currency) {
        return new LedgerEntryEntity(txId, accountId, "DEBIT", -Math.abs(amountMinor), currency);
    }

    public static LedgerEntryEntity credit(UUID txId, UUID accountId, long amountMinor, String currency) {
        return new LedgerEntryEntity(txId, accountId, "CREDIT", Math.abs(amountMinor), currency);
    }

    private LedgerEntryEntity(UUID txId, UUID accountId, String direction, long signedAmountMinor, String currency) {
        this.txId = txId;
        this.accountId = accountId;
        this.direction = direction;
        this.signedAmountMinor = signedAmountMinor;
        this.currency = currency;
        this.createdAt = Instant.now();
    }

    public Long getEntryId() {
        return entryId;
    }

    public UUID getTxId() {
        return txId;
    }

    public UUID getAccountId() {
        return accountId;
    }

    public String getDirection() {
        return direction;
    }

    public long getSignedAmountMinor() {
        return signedAmountMinor;
    }

    public String getCurrency() {
        return currency;
    }
}
