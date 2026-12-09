package com.vishalkumar.paymentengine;

import com.vishalkumar.paymentengine.domain.AccountEntity;
import com.vishalkumar.paymentengine.model.PaymentResponse;
import com.vishalkumar.paymentengine.model.TransferRequest;
import com.vishalkumar.paymentengine.repository.AccountRepository;
import com.vishalkumar.paymentengine.repository.LedgerEntryRepository;
import com.vishalkumar.paymentengine.repository.LedgerTransactionRepository;
import com.vishalkumar.paymentengine.service.ReconciliationService;
import com.vishalkumar.paymentengine.service.ReconciliationService.ReconciliationResult;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChaosConcurrencyIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(ChaosConcurrencyIntegrationTest.class);

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private LedgerTransactionRepository txRepository;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private ReconciliationService reconciliationService;

    @Test
    void hundredConcurrentIdenticalTransfersProduceZeroDuplicateCharges() throws InterruptedException {
        UUID srcId = UUID.randomUUID();
        UUID dstId = UUID.randomUUID();
        accountRepository.save(new AccountEntity(srcId, "Alice-Storm", "USD", 500_000L));
        accountRepository.save(new AccountEntity(dstId, "Bob-Storm", "USD", 100_000L));

        String idemKey = "storm-" + UUID.randomUUID();
        TransferRequest req = new TransferRequest(srcId, dstId, 10_000L, "USD", false, false);

        int threads = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        AtomicInteger ok200 = new AtomicInteger();
        AtomicInteger conflict409 = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.APPLICATION_JSON);
                    headers.set("Idempotency-Key", idemKey);
                    ResponseEntity<String> resp = restTemplate.postForEntity(
                            "/api/v1/payments/transfer",
                            new HttpEntity<>(req, headers),
                            String.class
                    );
                    if (resp.getStatusCode() == HttpStatus.OK) {
                        ok200.incrementAndGet();
                    } else if (resp.getStatusCode() == HttpStatus.CONFLICT) {
                        conflict409.incrementAndGet();
                    } else {
                        unexpected.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await(5, TimeUnit.SECONDS);
        start.countDown();
        done.await(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(unexpected.get()).isZero();
        assertThat(ok200.get()).isGreaterThanOrEqualTo(1);
        assertThat(ok200.get() + conflict409.get()).isEqualTo(threads);

        // Retry after storm completes -> deterministic idempotent replay
        HttpHeaders retryHeaders = new HttpHeaders();
        retryHeaders.setContentType(MediaType.APPLICATION_JSON);
        retryHeaders.set("Idempotency-Key", idemKey);
        ResponseEntity<PaymentResponse> replay = restTemplate.postForEntity(
                "/api/v1/payments/transfer", new HttpEntity<>(req, retryHeaders), PaymentResponse.class
        );
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getHeaders().getFirst("X-Idempotent-Replay")).isEqualTo("true");
        assertThat(replay.getBody()).isNotNull();
        assertThat(replay.getBody().idempotentReplay()).isTrue();

        // Exactly 1 ledger transaction & 0 duplicate charges
        assertThat(txRepository.findByIdempotencyKey(idemKey)).isPresent();
        AccountEntity srcAfter = accountRepository.findById(srcId).orElseThrow();
        AccountEntity dstAfter = accountRepository.findById(dstId).orElseThrow();
        assertThat(srcAfter.getBalanceMinor()).isEqualTo(490_000L);
        assertThat(dstAfter.getBalanceMinor()).isEqualTo(110_000L);
        assertThat(entryRepository.sumAllSignedAmounts()).isZero();

        log.info("CHAOS_IDEMPOTENCY_STORM threads={} ok200={} conflict409={} duplicate_charges=0",
                threads, ok200.get(), conflict409.get());
    }

    @Test
    void payloadHashMismatchReturns422UnprocessableEntity() {
        UUID srcId = UUID.randomUUID();
        UUID dstId = UUID.randomUUID();
        accountRepository.save(new AccountEntity(srcId, "Alice-Mismatch", "USD", 50_000L));
        accountRepository.save(new AccountEntity(dstId, "Bob-Mismatch", "USD", 10_000L));

        String idemKey = "mismatch-" + UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idemKey);

        TransferRequest first = new TransferRequest(srcId, dstId, 5_000L, "USD", false, false);
        ResponseEntity<PaymentResponse> firstResp = restTemplate.postForEntity(
                "/api/v1/payments/transfer", new HttpEntity<>(first, headers), PaymentResponse.class
        );
        assertThat(firstResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Reuse same Idempotency-Key with altered amount -> must reject 422
        TransferRequest tampered = new TransferRequest(srcId, dstId, 9_999L, "USD", false, false);
        ResponseEntity<String> mismatchResp = restTemplate.postForEntity(
                "/api/v1/payments/transfer", new HttpEntity<>(tampered, headers), String.class
        );
        assertThat(mismatchResp.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(mismatchResp.getBody()).contains("idempotency_payload_mismatch");
    }

    @Test
    void sixtyConcurrentBidirectionalTransfersCompleteWithZeroDeadlocksAndBalancedLedger() throws InterruptedException {
        UUID accountA = UUID.randomUUID();
        UUID accountB = UUID.randomUUID();
        accountRepository.save(new AccountEntity(accountA, "BiDir-A", "USD", 1_000_000L));
        accountRepository.save(new AccountEntity(accountB, "BiDir-B", "USD", 1_000_000L));

        int perDirection = 30;
        int totalThreads = perDirection * 2;
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch ready = new CountDownLatch(totalThreads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(totalThreads);

        AtomicInteger settled = new AtomicInteger();
        List<String> errors = java.util.Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < totalThreads; i++) {
            final boolean aToB = (i % 2 == 0);
            final String key = "bidir-" + UUID.randomUUID();
            TransferRequest req = aToB
                    ? new TransferRequest(accountA, accountB, 1_000L, "USD", false, false)
                    : new TransferRequest(accountB, accountA, 500L, "USD", false, false);

            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.APPLICATION_JSON);
                    headers.set("Idempotency-Key", key);
                    ResponseEntity<String> resp = restTemplate.postForEntity(
                            "/api/v1/payments/transfer", new HttpEntity<>(req, headers), String.class
                    );
                    if (resp.getStatusCode() == HttpStatus.OK) {
                        settled.incrementAndGet();
                    } else {
                        errors.add(resp.getStatusCode() + ": " + resp.getBody());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await(5, TimeUnit.SECONDS);
        start.countDown();
        done.await(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(errors).isEmpty();
        assertThat(settled.get()).isEqualTo(totalThreads);

        // Net change: 30 * (-1000 + 500) = -15,000 for A; +15,000 for B
        AccountEntity afterA = accountRepository.findById(accountA).orElseThrow();
        AccountEntity afterB = accountRepository.findById(accountB).orElseThrow();
        assertThat(afterA.getBalanceMinor()).isEqualTo(985_000L);
        assertThat(afterB.getBalanceMinor()).isEqualTo(1_015_000L);
        assertThat(entryRepository.sumAllSignedAmounts()).isZero();

        log.info("CHAOS_BIDIRECTIONAL_CONCURRENCY transfers={} deadlocks=0 global_ledger_sum=0", settled.get());
    }

    @Test
    void crashRecoveryReconciliationSettlesStuckProcessingKeyExactlyOnce() {
        UUID srcId = UUID.randomUUID();
        UUID dstId = UUID.randomUUID();
        accountRepository.save(new AccountEntity(srcId, "Crash-Src", "USD", 100_000L));
        accountRepository.save(new AccountEntity(dstId, "Crash-Dst", "USD", 10_000L));

        String idemKey = "crash-" + UUID.randomUUID();
        TransferRequest crashReq = new TransferRequest(srcId, dstId, 7_500L, "USD", false, true);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idemKey);

        // Step 1: Downstream gateway settles, JVM simulates crash before ledger commit (503, key stays PROCESSING)
        ResponseEntity<String> crashResp = restTemplate.postForEntity(
                "/api/v1/payments/transfer", new HttpEntity<>(crashReq, headers), String.class
        );
        assertThat(crashResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(txRepository.findByIdempotencyKey(idemKey)).isEmpty();

        // Step 2: Reconciliation job runs after PROCESSING lock expires -> settles missed ledger transaction
        ReconciliationResult result = reconciliationService.reconcileAt(Instant.now().plusSeconds(60));
        assertThat(result.settled()).isGreaterThanOrEqualTo(1);
        assertThat(txRepository.findByIdempotencyKey(idemKey)).isPresent();
        assertThat(accountRepository.findById(srcId).orElseThrow().getBalanceMinor()).isEqualTo(92_500L);
        assertThat(accountRepository.findById(dstId).orElseThrow().getBalanceMinor()).isEqualTo(17_500L);
        assertThat(entryRepository.sumAllSignedAmounts()).isZero();

        // Step 3: Client retries original request -> receives idempotent replay with 0 duplicate charges
        TransferRequest normalRetry = new TransferRequest(srcId, dstId, 7_500L, "USD", false, false);
        ResponseEntity<PaymentResponse> replayResp = restTemplate.postForEntity(
                "/api/v1/payments/transfer", new HttpEntity<>(normalRetry, headers), PaymentResponse.class
        );
        assertThat(replayResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replayResp.getBody()).isNotNull();
        assertThat(replayResp.getBody().idempotentReplay()).isTrue();
        assertThat(accountRepository.findById(srcId).orElseThrow().getBalanceMinor()).isEqualTo(92_500L);
    }
}
