# Idempotent Payment Engine & Double-Entry Ledger

Crash-proof **Idempotent Payment Processor & Double-Entry Ledger Service** built with **Java 21**, **Spring Boot 3.4**, **Flyway**, and **PostgreSQL 16**.

Enforces strict `Idempotency-Key` deduplication with SHA-256 payload-hash validation, **immutable zero-sum double-entry bookkeeping**, deadlock-free **canonical UUID ordering + `@Version` Optimistic Concurrency Control**, and a **crash-recovery reconciliation job** for stuck `PROCESSING` keys.

---

## Idempotency Key State Machine & Crash Recovery

```mermaid
stateDiagram-v2
    [*] --> PROCESSING: INSERT ... ON CONFLICT DO NOTHING<br/>(claims lock + SHA-256 request_hash)
    PROCESSING --> PROCESSING: Duplicate concurrent request<br/>-> 409 Conflict (Retry-After: 1)
    PROCESSING --> COMPLETED: Gateway settled + Ledger ACID commit<br/>(stores HTTP 200 JSON response_payload)
    PROCESSING --> FAILED: Gateway 502 / Insufficient Funds 422<br/>(marks FAILED in REQUIRES_NEW tx)
    PROCESSING --> RECONCILING: Worker crashed past locked_until TTL
    RECONCILING --> COMPLETED: BankGateway lookup confirms capture<br/>-> Idempotent ledger settlement
    RECONCILING --> FAILED: BankGateway lookup shows no capture<br/>-> Marks FAILED (504)
    COMPLETED --> COMPLETED: Retry with same request_hash<br/>-> Cached 200 (X-Idempotent-Replay: true)
    COMPLETED --> REJECTED_422: Retry with different request_hash<br/>-> 422 Unprocessable Entity
```

---

## Core Concurrency & Financial Integrity Guarantees

- **Zero Duplicate Charges (`IdempotencyService`):** Atomically claims `Idempotency-Key` via PostgreSQL `INSERT ... ON CONFLICT DO NOTHING` in a `REQUIRES_NEW` transaction. Concurrent identical bursts receive `409 Conflict`, completed retries receive cached `200 OK` (`X-Idempotent-Replay: true`), and payload tampering with the same key is rejected with `422 Unprocessable Entity`.
- **Zero Deadlocks (`LedgerSettlementService`):** Acquires and flushes accounts in **canonical ascending UUID order** (`min(src, dst)` -> `max(src, dst)`) combined with JPA `@Version` Optimistic Concurrency Control and bounded jittered retries (`80` max attempts), completely eliminating lock-order cycles on opposing `A->B` and `B->A` bursts.
- **Double-Entry Bookkeeping Invariant (`V1__init_ledger_and_idempotency.sql`):** Every transfer writes a paired `DEBIT` (`-amount`) and `CREDIT` (`+amount`) row to `ledger_entries` with PostgreSQL `CHECK` constraints, ensuring `SUM(signed_amount_minor) == 0` globally at all times.
- **Crash-Recovery Reconciliation (`ReconciliationService`):** `@Scheduled` background sweeper scans `PROCESSING` keys whose `locked_until` TTL expired after a worker crash, queries `BankGatewayClient`, and idempotently settles missed ledger transactions via `ledger_transactions.idempotency_key` `UNIQUE` protection.

---

## Measured Chaos & Concurrency Results (PostgreSQL 16)

Verified via JUnit 5 integration tests (`mvn -B test`) and live Docker Compose chaos benchmark (`scripts/chaos_bench.py` against `postgres:16-alpine`):

| Scenario | Test Load | Measured Outcome |
| :--- | :--- | :--- |
| **Idempotency Storm** | `100` concurrent identical transfers (`Idempotency-Key`) | `1` settled (`200`), `99` blocked in-flight (`409`), **`0` duplicate charges**, deterministic replay after completion |
| **Bi-Directional Hot-Account Chaos** | `30 A->B` + `30 B->A` concurrent transfers (`60` total) | **`60 / 60` settled (`0` deadlocks)**, `96.8 RPS`, `p50 = 211.99 ms`, `p95 = 536.25 ms` |
| **Double-Entry Ledger Invariant** | Across all transactions & crash recoveries | **`SUM(signed_amount_minor) == 0`** (`balanced = true`) |
| **Payload Hash Tampering** | Reused `Idempotency-Key` with altered `amountMinor` | Rejected **`422 Unprocessable Entity`** |
| **Crash-Recovery Reconciliation** | Simulated `503` crash after gateway capture | `ReconciliationService` settled **`1 / 1`** missed tx with **`0` duplicate charges** on retry |

*(Integration suite: **4 / 4 passed** in `7.99 s` against PostgreSQL 16 + Flyway migrations.)*

---

## Quickstart (Docker Compose)

```bash
cp .env.example .env
docker compose up -d --build
```

Run the live chaos & throughput verification script:

```bash
python3 scripts/chaos_bench.py --base-url http://localhost:8081
```

Manual API walkthrough:

```bash
# 1. Create two accounts
curl -s -X POST http://localhost:8081/api/v1/accounts \
  -H "Content-Type: application/json" \
  -d '{"ownerName":"Alice","currency":"USD","initialBalanceMinor":100000}' | python3 -m json.tool

curl -s -X POST http://localhost:8081/api/v1/accounts \
  -H "Content-Type: application/json" \
  -d '{"ownerName":"Bob","currency":"USD","initialBalanceMinor":50000}' | python3 -m json.tool

# 2. Execute idempotent transfer (repeat with same Idempotency-Key -> X-Idempotent-Replay: true)
curl -i -s -X POST http://localhost:8081/api/v1/payments/transfer \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: pay-demo-001" \
  -d '{"sourceAccountId":"<ALICE_ID>","destinationAccountId":"<BOB_ID>","amountMinor":2500,"currency":"USD"}'

# 3. Verify global double-entry ledger invariant (globalSignedSumMinor == 0)
curl -s http://localhost:8081/api/v1/ledger/invariant | python3 -m json.tool
```

---

## Running Tests Locally

```bash
docker compose up -d postgres
mvn -B test
```

## Project Layout

```text
idempotent-payment-engine/
├── src/main/resources/db/migration/
│   └── V1__init_ledger_and_idempotency.sql   # Flyway DDL + double-entry CHECK constraints
├── src/main/java/com/vishalkumar/paymentengine/
│   ├── domain/                                # Account (@Version), LedgerTransaction, LedgerEntry, IdempotencyKey
│   ├── service/
│   │   ├── IdempotencyService.java            # Atomic INSERT ON CONFLICT claim + SHA-256 hash check
│   │   ├── LedgerSettlementService.java       # Canonical UUID ordering + OCC bounded retries
│   │   ├── PaymentService.java                # End-to-end payment orchestrator
│   │   ├── BankGatewayClient.java             # Simulated flaky downstream clearing gateway
│   │   └── ReconciliationService.java         # @Scheduled crash-recovery sweeper
│   └── controller/PaymentController.java      # Accounts, Transfers, Ledger Invariant, Reconcile APIs
├── src/test/java/com/vishalkumar/paymentengine/
│   └── ChaosConcurrencyIntegrationTest.java   # 100-thread storm, 60-thread bi-dir, mismatch, crash tests
├── scripts/chaos_bench.py                     # Live Docker Compose chaos & latency benchmark
├── docker-compose.yml                         # Spring Boot + PostgreSQL 16
└── .github/workflows/ci.yml                   # GitHub Actions CI with PostgreSQL 16 service
```
