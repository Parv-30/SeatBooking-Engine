package com.ledger.ledgerservice.service;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.api.dto.TransactionDetailResponse;
import com.ledger.ledgerservice.api.dto.TransactionSummaryResponse;
import com.ledger.ledgerservice.api.dto.EntryResponse;
import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.domain.Transaction;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.EntryRepository;
import com.ledger.ledgerservice.repository.OutboxRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class TransactionServiceIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    static com.sun.net.httpserver.HttpServer stubHoldsService;
    static final java.util.concurrent.atomic.AtomicLong stubbedHeldBalance = new java.util.concurrent.atomic.AtomicLong(0L);
    /** What the stub reports when the request carries ?excludeHoldId= (a hold capture). */
    static final java.util.concurrent.atomic.AtomicLong stubbedHeldBalanceExcludingHold = new java.util.concurrent.atomic.AtomicLong(0L);
    static final java.util.concurrent.atomic.AtomicReference<String> lastHeldBalanceQuery = new java.util.concurrent.atomic.AtomicReference<>();

    @DynamicPropertySource
    static void registerDatasource(DynamicPropertyRegistry registry) throws Exception {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);

        stubHoldsService = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(0), 0);
        stubHoldsService.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String accountRef = path.substring("/accounts/".length(), path.length() - "/held-balance".length());
            String query = exchange.getRequestURI().getQuery();
            lastHeldBalanceQuery.set(query);
            long held = query != null && query.contains("excludeHoldId=")
                    ? stubbedHeldBalanceExcludingHold.get() : stubbedHeldBalance.get();
            String body = "{\"accountRef\":\"" + accountRef + "\",\"heldBalanceMinor\":" + held + "}";
            byte[] response = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubHoldsService.start();
        registry.add("holds.base-url", () -> "http://localhost:" + stubHoldsService.getAddress().getPort());
        registry.add("holds.held-balance-timeout-ms", () -> "2000");
    }

    @Autowired
    private TransactionService transactionService;
    @Autowired
    private AccountRepository accountRepository;
    @Autowired
    private EntryRepository entryRepository;
    @Autowired
    private OutboxRepository outboxRepository;
    @Autowired
    private TransactionRepository transactionRepository;
    @Autowired
    io.micrometer.core.instrument.MeterRegistry meterRegistry;
    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @Autowired
    private IdempotencyHasher idempotencyHasher;
    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @BeforeEach
    void seedAccounts() {
        // Delete in FK-safe child-to-parent order: entries and outbox rows reference
        // transactions/accounts from prior tests in this class (same Postgres container),
        // so accounts can't be cleared first without violating entries_account_id_fkey.
        entryRepository.deleteAll();
        outboxRepository.deleteAll();
        // Reversals reference their original (reversal_of_transaction_id FK): unlink first so
        // rows can be deleted in any order.
        jdbcTemplate.update("UPDATE transactions SET reversal_of_transaction_id = NULL");
        transactionRepository.deleteAll();
        accountRepository.deleteAll();
        accountRepository.save(new Account(UUID.randomUUID(), "acct-a", "A", "USD", 10_000L, AccountStatus.ACTIVE, null));
        accountRepository.save(new Account(UUID.randomUUID(), "acct-b", "B", "USD", 5_000L, AccountStatus.ACTIVE, null));
    }

    @Test
    void postsATransferAndWritesEntriesBalancesAndOutboxAtomically() {
        var request = new CreateTransactionRequest("acct-a", "acct-b", 2_000L, "USD", "test transfer");

        TransactionResponse response = transactionService.postTransaction(request, "key-1");

        assertThat(response.replay()).isFalse();
        assertThat(response.status()).isEqualTo("POSTED");

        Account debit = accountRepository.findByAccountRef("acct-a").orElseThrow();
        Account credit = accountRepository.findByAccountRef("acct-b").orElseThrow();
        assertThat(debit.getBalanceMinor()).isEqualTo(8_000L);
        assertThat(credit.getBalanceMinor()).isEqualTo(7_000L);

        assertThat(entryRepository.findByTransactionId(response.transactionId())).hasSize(2);
        assertThat(outboxRepository.findAll()).hasSize(1);
    }

    @Test
    void sameIdempotencyKeyAndBodyReturnsReplayWithoutDoublePosting() {
        var request = new CreateTransactionRequest("acct-a", "acct-b", 1_000L, "USD", "replay test");

        TransactionResponse first = transactionService.postTransaction(request, "key-2");
        TransactionResponse second = transactionService.postTransaction(request, "key-2");

        assertThat(first.replay()).isFalse();
        assertThat(second.replay()).isTrue();
        assertThat(second.transactionId()).isEqualTo(first.transactionId());

        Account debit = accountRepository.findByAccountRef("acct-a").orElseThrow();
        assertThat(debit.getBalanceMinor()).isEqualTo(9_000L); // debited exactly once
    }

    @Test
    void sameIdempotencyKeyDifferentBodyThrowsConflict() {
        var first = new CreateTransactionRequest("acct-a", "acct-b", 1_000L, "USD", "first");
        var different = new CreateTransactionRequest("acct-a", "acct-b", 2_000L, "USD", "different");

        transactionService.postTransaction(first, "key-3");

        assertThatThrownBy(() -> transactionService.postTransaction(different, "key-3"))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void insufficientFundsThrowsAndMutatesNothing() {
        var request = new CreateTransactionRequest("acct-b", "acct-a", 999_999L, "USD", "too much");

        assertThatThrownBy(() -> transactionService.postTransaction(request, "key-4"))
                .isInstanceOf(InsufficientFundsException.class);

        Account b = accountRepository.findByAccountRef("acct-b").orElseThrow();
        assertThat(b.getBalanceMinor()).isEqualTo(5_000L);
    }

    @Test
    void fxClearingAccountMayBeDebitedBelowZero() {
        accountRepository.save(new Account(UUID.randomUUID(), "fx-clearing-USD", "FX clearing USD",
                "USD", 0L, AccountStatus.ACTIVE, null));
        var request = new CreateTransactionRequest("fx-clearing-USD", "acct-a", 7_500L, "USD",
                "clearing payout");

        TransactionResponse response = transactionService.postTransaction(request, "key-clearing-negative");

        assertThat(response.status()).isEqualTo("POSTED");
        Account clearing = accountRepository.findByAccountRef("fx-clearing-USD").orElseThrow();
        assertThat(clearing.getBalanceMinor()).isEqualTo(-7_500L);
        Account credited = accountRepository.findByAccountRef("acct-a").orElseThrow();
        assertThat(credited.getBalanceMinor()).isEqualTo(17_500L);
    }

    @Test
    void ordinaryAccountStillCannotBeDebitedBelowZero() {
        // Regression guard: the fx-clearing- bypass must not weaken the check for real accounts.
        var request = new CreateTransactionRequest("acct-b", "acct-a", 5_001L, "USD", "one minor unit too much");

        assertThatThrownBy(() -> transactionService.postTransaction(request, "key-ordinary-negative"))
                .isInstanceOf(InsufficientFundsException.class);

        Account b = accountRepository.findByAccountRef("acct-b").orElseThrow();
        assertThat(b.getBalanceMinor()).isEqualTo(5_000L);
    }

    @Test
    void concurrentRequestsWithSameNewIdempotencyKeyResultInExactlyOnePost() throws InterruptedException {
        int threadCount = 8;
        var request = new CreateTransactionRequest("acct-a", "acct-b", 100L, "USD", "race test");
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        AtomicInteger successes = new AtomicInteger(0);
        List<TransactionResponse> responses = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        for (int i = 0; i < threadCount; i++) {
            pool.submit(() -> {
                try {
                    startLatch.await();
                    responses.add(transactionService.postTransaction(request, "key-race"));
                    successes.incrementAndGet();
                } catch (InterruptedException ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertThat(doneLatch.await(15, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        assertThat(successes.get()).isEqualTo(threadCount);
        assertThat(responses.stream().map(TransactionResponse::transactionId).distinct()).hasSize(1);
        assertThat(responses.stream().filter(r -> !r.replay())).hasSize(1);

        Account debit = accountRepository.findByAccountRef("acct-a").orElseThrow();
        assertThat(debit.getBalanceMinor()).isEqualTo(9_900L); // debited exactly once, not 8x
    }

    @Test
    void aHeldAmountReducesAvailableFundsEvenThoughPostedBalanceWouldCoverIt() {
        // acct-a has 10,000 posted (seeded in @BeforeEach) with 9,500 held, leaving only 500
        // truly available.
        stubbedHeldBalance.set(9_500L);

        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", 1_000L, "USD", "should fail: held funds"),
                "held-funds-test-1"))
                .isInstanceOf(InsufficientFundsException.class);

        stubbedHeldBalance.set(0L);
    }

    @Test
    void aTransferWithinTheHeldAdjustedAvailableBalanceSucceeds() {
        stubbedHeldBalance.set(9_500L);

        var response = transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", 500L, "USD", "should succeed: within available"),
                "held-funds-test-2");

        assertThat(response.status()).isEqualTo("POSTED");
        stubbedHeldBalance.set(0L);
    }

    @Test
    void fxClearingAccountsSkipTheHeldBalanceCheckEntirely() {
        // Even if the stub were to report a huge held balance, fx-clearing- accounts must never
        // call out to Holds Service at all -- set an impossibly large held amount to prove the
        // check is skipped, not merely satisfied.
        stubbedHeldBalance.set(Long.MAX_VALUE / 2);

        accountRepository.save(new Account(UUID.randomUUID(), "fx-clearing-USD", "FX clearing USD",
                "USD", 0L, AccountStatus.ACTIVE, null));

        var response = transactionService.postTransaction(
                new CreateTransactionRequest("fx-clearing-USD", "acct-a", 500L, "USD", "clearing account bypass"),
                "held-funds-test-3");

        assertThat(response.status()).isEqualTo("POSTED");
        stubbedHeldBalance.set(0L);
    }

    @Test
    void externalClearingAccountsSkipTheHeldBalanceCheckEntirely() {
        // Same guarantee as fx-clearing-, extended to external-clearing- accounts used by the
        // Gateway Simulator's deposit/withdrawal/reversal postings against a suspense account.
        stubbedHeldBalance.set(Long.MAX_VALUE / 2);

        accountRepository.save(new Account(UUID.randomUUID(), "external-clearing-USD",
                "External clearing USD", "USD", 1_000_000L, AccountStatus.ACTIVE, null));

        var response = transactionService.postTransaction(
                new CreateTransactionRequest("external-clearing-USD", "acct-a", 5_000L, "USD",
                        "reversal test", "WITHDRAWAL_EXTERNAL"),
                "clearing-check-key-1");

        assertThat(response.status()).isEqualTo("POSTED");
        Account credited = accountRepository.findByAccountRef("acct-a").orElseThrow();
        assertThat(credited.getBalanceMinor()).isEqualTo(15_000L);
        stubbedHeldBalance.set(0L);
    }

    @Test
    void postingATransactionRecordsATransactionLatencyTimer() {
        transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", 100L, "USD", "metrics test"),
                "metrics-latency-test-1");

        var timer = meterRegistry.find("ledger.transaction.latency").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isGreaterThanOrEqualTo(1L);
    }

    @Test
    void aFailedTransactionIncrementsTheFailedTransactionsCounterTaggedByExceptionType() {
        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "nonexistent-account-xyz", 100L, "USD", "should fail"),
                "metrics-failure-test-1"))
                .isInstanceOf(AccountNotFoundException.class);

        var counter = meterRegistry.find("ledger.transaction.failed")
                .tag("exception", "AccountNotFoundException")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void retryingTheSameIdempotencyKeyIncrementsTheReplayCounter() {
        var request = new CreateTransactionRequest("acct-a", "acct-b", 100L, "USD", "replay metrics test");
        transactionService.postTransaction(request, "metrics-replay-test-1");
        double before = meterRegistry.find("ledger.idempotency.replay").counter() == null
                ? 0.0 : meterRegistry.find("ledger.idempotency.replay").counter().count();

        var replayResponse = transactionService.postTransaction(request, "metrics-replay-test-1");

        assertThat(replayResponse.replay()).isTrue();
        double after = meterRegistry.find("ledger.idempotency.replay").counter().count();
        assertThat(after).isEqualTo(before + 1.0);
    }

    @Test
    void postingWithoutTransactionTypeDefaultsToTransfer() {
        CreateTransactionRequest request = new CreateTransactionRequest(
                "acct-a", "acct-b", 500L, "USD", "no type specified");
        TransactionResponse response = transactionService.postTransaction(request, "txtype-default-key-1");

        Transaction saved = transactionRepository.findById(response.transactionId()).orElseThrow();
        assertThat(saved.getTransactionType()).isEqualTo("TRANSFER");
    }

    @Test
    void postingWithExplicitTransactionTypePersistsIt() {
        CreateTransactionRequest request = new CreateTransactionRequest(
                "acct-a", "acct-b", 500L, "USD", "withdrawal", "WITHDRAWAL_EXTERNAL");
        TransactionResponse response = transactionService.postTransaction(request, "txtype-explicit-key-1");

        Transaction saved = transactionRepository.findById(response.transactionId()).orElseThrow();
        assertThat(saved.getTransactionType()).isEqualTo("WITHDRAWAL_EXTERNAL");
    }

    @Test
    void listTransactionsWithNoFiltersReturnsAllTransactions() {
        transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 100L, "USD", "list test"), "list-test-key-1");

        List<TransactionSummaryResponse> results = transactionService.listTransactions(null, null, null, null);

        assertThat(results).extracting(TransactionSummaryResponse::debitAccountRef).contains("acct-a");
    }

    @Test
    void listTransactionsFiltersByAccountRefOnEitherSide() {
        TransactionResponse posted = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 200L, "USD", "filter test"), "filter-test-key-1");

        List<TransactionSummaryResponse> debitSideResults =
                transactionService.listTransactions("acct-a", null, null, null);
        List<TransactionSummaryResponse> creditSideResults =
                transactionService.listTransactions("acct-b", null, null, null);

        assertThat(debitSideResults).extracting(TransactionSummaryResponse::transactionId)
                .contains(posted.transactionId());
        assertThat(creditSideResults).extracting(TransactionSummaryResponse::transactionId)
                .contains(posted.transactionId());
    }

    @Test
    void listTransactionsFiltersByStatus() {
        transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 50L, "USD", "status filter test"), "status-filter-key-1");

        List<TransactionSummaryResponse> postedResults = transactionService.listTransactions(null, "POSTED", null, null);
        List<TransactionSummaryResponse> failedResults = transactionService.listTransactions(null, "FAILED", null, null);

        assertThat(postedResults).isNotEmpty();
        assertThat(failedResults).isEmpty();
    }

    @Test
    void listTransactionsFiltersBySinceAndUntil() {
        TransactionResponse posted = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 75L, "USD", "date filter test"), "date-filter-key-1");
        Instant beforePosting = Instant.now().minusSeconds(60);
        Instant afterPosting = Instant.now().plusSeconds(60);

        List<TransactionSummaryResponse> inRangeResults =
                transactionService.listTransactions(null, null, beforePosting, afterPosting);
        List<TransactionSummaryResponse> outOfRangeResults =
                transactionService.listTransactions(null, null, afterPosting, null);

        assertThat(inRangeResults).extracting(TransactionSummaryResponse::transactionId)
                .contains(posted.transactionId());
        assertThat(outOfRangeResults).extracting(TransactionSummaryResponse::transactionId)
                .doesNotContain(posted.transactionId());
    }

    @Test
    void getTransactionReturnsDetailWithEntries() {
        TransactionResponse posted = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 300L, "USD", "detail test"), "detail-test-key-1");

        TransactionDetailResponse detail = transactionService.getTransaction(posted.transactionId());

        assertThat(detail.transactionId()).isEqualTo(posted.transactionId());
        assertThat(detail.entries()).hasSize(2);
        assertThat(detail.entries()).extracting(EntryResponse::direction).containsExactlyInAnyOrder("DEBIT", "CREDIT");
    }

    @Test
    void getTransactionThrowsWhenNotFound() {
        assertThatThrownBy(() -> transactionService.getTransaction(UUID.randomUUID()))
                .isInstanceOf(TransactionNotFoundException.class);
    }

    @Test
    void reversingATransactionPostsACompensatingTransactionWithSwappedAccounts() {
        TransactionResponse original = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 400L, "USD", "reversal source"), "reverse-test-key-1");

        TransactionSummaryResponse reversal = transactionService.reverseTransaction(original.transactionId());

        assertThat(reversal.debitAccountRef()).isEqualTo("acct-b");
        assertThat(reversal.creditAccountRef()).isEqualTo("acct-a");
        assertThat(reversal.amountMinor()).isEqualTo(400L);
        assertThat(reversal.currency()).isEqualTo("USD");
        assertThat(reversal.reversalOfTransactionId()).isEqualTo(original.transactionId());
        assertThat(reversal.transactionType()).isEqualTo("REVERSAL");

        TransactionDetailResponse originalDetail = transactionService.getTransaction(original.transactionId());
        assertThat(originalDetail.status()).isEqualTo("REVERSED");
    }

    @Test
    void reversingAnAlreadyReversedTransactionThrowsConflict() {
        TransactionResponse original = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 150L, "USD", "double reversal test"), "double-reverse-key-1");
        transactionService.reverseTransaction(original.transactionId());

        assertThatThrownBy(() -> transactionService.reverseTransaction(original.transactionId()))
                .isInstanceOf(TransactionAlreadyReversedException.class);
    }

    @Test
    void reversingAReversalThrowsConflict() {
        TransactionResponse original = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 250L, "USD", "chain reversal test"), "chain-reverse-key-1");
        TransactionSummaryResponse reversal = transactionService.reverseTransaction(original.transactionId());

        assertThatThrownBy(() -> transactionService.reverseTransaction(reversal.transactionId()))
                .isInstanceOf(CannotReverseAReversalException.class);
    }

    @Test
    void aMirroredPostingUnderTheAdminReversalKeyIsLinkedAsTheReversal() {
        // How Gateway Simulator compensates a failed withdrawal: a plain posting that mirrors the
        // original under the admin-reversal key, before any admin reverse call.
        TransactionResponse original = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 220L, "USD", "gateway reversal source"), "gw-reverse-source-1");
        TransactionResponse gatewayReversal = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-b", "acct-a", 220L, "USD", "gateway compensation", "REVERSAL"),
                TransactionService.ADMIN_REVERSAL_KEY_PREFIX + original.transactionId());

        assertThat(transactionService.getTransaction(original.transactionId()).status()).isEqualTo("REVERSED");
        assertThatThrownBy(() -> transactionService.reverseTransaction(original.transactionId()))
                .isInstanceOf(TransactionAlreadyReversedException.class);
        assertThatThrownBy(() -> transactionService.reverseTransaction(gatewayReversal.transactionId()))
                .isInstanceOf(CannotReverseAReversalException.class);
    }

    @Test
    void aNonMirroredPostingUnderTheAdminReversalKeyIsNotTreatedAsAReversal() {
        TransactionResponse original = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 230L, "USD", "mismatch source"), "gw-reverse-mismatch-1");
        transactionService.postTransaction(new CreateTransactionRequest(
                "acct-b", "acct-a", 1L, "USD", "not a mirror", "REVERSAL"),
                TransactionService.ADMIN_REVERSAL_KEY_PREFIX + original.transactionId());

        assertThat(transactionService.getTransaction(original.transactionId()).status()).isEqualTo("POSTED");
    }

    @Test
    void reversingTheSameTransactionTwiceConcurrentlyViaRetryProducesExactlyOneReversal() {
        TransactionResponse original = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 350L, "USD", "idempotent reversal test"), "idempotent-reverse-key-1");

        TransactionSummaryResponse firstAttempt = transactionService.reverseTransaction(original.transactionId());
        // A caller retrying after a lost response (e.g. a timeout) would call reverseTransaction
        // again for the same original id -- but by then the original is already REVERSED, so this
        // should throw TransactionAlreadyReversedException rather than silently succeeding twice.
        // This IS the correct behavior (not a bug): the deterministic idempotency key on the
        // underlying postTransaction call protects against a race where two reversal requests
        // are in flight simultaneously before either has committed; once one has fully committed
        // and the original is marked REVERSED, a second top-level call correctly rejects via the
        // already-reversed check, which is a stronger and simpler guarantee for this admin-only
        // endpoint than allowing a silent replay.
        assertThatThrownBy(() -> transactionService.reverseTransaction(original.transactionId()))
                .isInstanceOf(TransactionAlreadyReversedException.class);

        List<TransactionSummaryResponse> allReversalsOfOriginal =
                transactionService.listTransactions(null, null, null, null).stream()
                        .filter(t -> original.transactionId().equals(t.reversalOfTransactionId()))
                        .toList();
        assertThat(allReversalsOfOriginal).hasSize(1);
    }

    // ---- C2: currency ----------------------------------------------------------------------

    @Test
    void aTransactionWhoseCurrencyDiffersFromAnAccountIsRejectedAndMutatesNothing() {
        accountRepository.save(new Account(UUID.randomUUID(), "acct-gbp", "GBP", "GBP", 0L, AccountStatus.ACTIVE, null));

        // USD request, GBP credit account: would have turned $100 into 100 GBP.
        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-gbp", 10_000L, "USD", "usd to gbp"), "ccy-1"))
                .isInstanceOf(CurrencyMismatchException.class);
        // GBP request, USD debit account.
        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-gbp", 10_000L, "GBP", "gbp from usd"), "ccy-2"))
                .isInstanceOf(CurrencyMismatchException.class);
        // A currency neither account has.
        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", 100L, "XYZ", "bogus currency"), "ccy-3"))
                .isInstanceOf(CurrencyMismatchException.class);

        assertThat(accountRepository.findByAccountRef("acct-a").orElseThrow().getBalanceMinor()).isEqualTo(10_000L);
        assertThat(accountRepository.findByAccountRef("acct-gbp").orElseThrow().getBalanceMinor()).isZero();
        assertThat(transactionRepository.findAll()).isEmpty();
    }

    // ---- C5: hold capture ------------------------------------------------------------------

    @Test
    void aHoldCaptureIsNotBlockedByTheHoldItCaptures() {
        // Balance 10,000 with a 6,000 hold: available is 4,000, so an ordinary 6,000 debit fails,
        // but capturing that very hold excludes it (Holds Service reports 0 held without it).
        UUID holdId = UUID.randomUUID();
        stubbedHeldBalance.set(6_000L);
        stubbedHeldBalanceExcludingHold.set(0L);
        try {
            assertThatThrownBy(() -> transactionService.postTransaction(
                    new CreateTransactionRequest("acct-a", "acct-b", 6_000L, "USD", "not a capture"), "capture-0"))
                    .isInstanceOf(InsufficientFundsException.class);

            TransactionResponse response = transactionService.postTransaction(
                    new CreateTransactionRequest("acct-a", "acct-b", 6_000L, "USD", "hold capture"),
                    "hold-capture-" + holdId, holdId);

            assertThat(response.status()).isEqualTo("POSTED");
            assertThat(lastHeldBalanceQuery.get()).isEqualTo("excludeHoldId=" + holdId);
            assertThat(accountRepository.findByAccountRef("acct-a").orElseThrow().getBalanceMinor()).isEqualTo(4_000L);
        } finally {
            stubbedHeldBalance.set(0L);
            stubbedHeldBalanceExcludingHold.set(0L);
        }
    }

    @Test
    void aHoldCaptureStillRespectsOtherHolds() {
        UUID holdId = UUID.randomUUID();
        stubbedHeldBalance.set(9_000L);
        stubbedHeldBalanceExcludingHold.set(5_000L); // another 5,000 hold remains
        try {
            assertThatThrownBy(() -> transactionService.postTransaction(
                    new CreateTransactionRequest("acct-a", "acct-b", 6_000L, "USD", "capture too big"),
                    "hold-capture-" + holdId, holdId))
                    .isInstanceOf(InsufficientFundsException.class);
        } finally {
            stubbedHeldBalance.set(0L);
            stubbedHeldBalanceExcludingHold.set(0L);
        }
    }

    // ---- H1: concurrent transfers, different keys ------------------------------------------

    @Test
    void concurrentTransfersWithDifferentIdempotencyKeysOnASharedAccountAllSucceed() throws InterruptedException {
        accountRepository.save(new Account(UUID.randomUUID(), "acct-c", "C", "USD", 0L, AccountStatus.ACTIVE, null));
        int threadCount = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        List<Throwable> failures = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        for (int i = 0; i < threadCount; i++) {
            int n = i;
            pool.submit(() -> {
                try {
                    startLatch.await();
                    // Every transfer debits the shared acct-a; half credit acct-b, half acct-c,
                    // so the lock sets overlap in both orders.
                    String credit = n % 2 == 0 ? "acct-b" : "acct-c";
                    transactionService.postTransaction(
                            new CreateTransactionRequest("acct-a", credit, 100L, "USD", "shared-account race"),
                            "shared-race-" + n);
                } catch (Throwable t) {
                    failures.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertThat(doneLatch.await(30, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        assertThat(failures).isEmpty();
        assertThat(accountRepository.findByAccountRef("acct-a").orElseThrow().getBalanceMinor()).isEqualTo(9_200L);
        assertThat(accountRepository.findByAccountRef("acct-b").orElseThrow().getBalanceMinor()).isEqualTo(5_400L);
        assertThat(accountRepository.findByAccountRef("acct-c").orElseThrow().getBalanceMinor()).isEqualTo(400L);
        assertThat(transactionRepository.findAll()).hasSize(threadCount);
    }

    // ---- Outbox payload account versions (contract for Holds Service H10) ------------------

    @Test
    void outboxPayloadCarriesThePostUpdateAccountVersions() throws Exception {
        TransactionResponse first = transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", 100L, "USD", "version 1"), "version-key-1");
        TransactionResponse second = transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", 100L, "USD", "version 2"), "version-key-2");

        var firstPayload = payloadOf(first.transactionId());
        var secondPayload = payloadOf(second.transactionId());
        Account a = accountRepository.findByAccountRef("acct-a").orElseThrow();
        Account b = accountRepository.findByAccountRef("acct-b").orElseThrow();

        // The second payload carries exactly the versions now stored in the rows...
        assertThat(secondPayload.get("debitAccountVersion").asLong()).isEqualTo(a.getVersion());
        assertThat(secondPayload.get("creditAccountVersion").asLong()).isEqualTo(b.getVersion());
        // ...and each posting advanced them by one.
        assertThat(secondPayload.get("debitAccountVersion").asLong())
                .isEqualTo(firstPayload.get("debitAccountVersion").asLong() + 1);
        assertThat(secondPayload.get("creditAccountVersion").asLong())
                .isEqualTo(firstPayload.get("creditAccountVersion").asLong() + 1);
        // Existing fields are unchanged.
        assertThat(secondPayload.get("debitAccountBalanceAfter").asLong()).isEqualTo(9_800L);
        assertThat(secondPayload.get("transactionType").asText()).isEqualTo("TRANSFER");
    }

    private com.fasterxml.jackson.databind.JsonNode payloadOf(UUID transactionId) throws Exception {
        String json = jdbcTemplate.queryForObject(
                "SELECT payload::text FROM outbox WHERE aggregate_id = ?", String.class, transactionId);
        return objectMapper.readTree(json);
    }

    // ---- M1: reversal atomicity ------------------------------------------------------------

    @Test
    void concurrentReversalsOfTheSameTransactionProduceExactlyOneLinkedReversal() throws InterruptedException {
        TransactionResponse original = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 300L, "USD", "concurrent reversal"), "concurrent-reverse-key-1");
        int threadCount = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        List<Throwable> unexpected = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        for (int i = 0; i < threadCount; i++) {
            pool.submit(() -> {
                try {
                    startLatch.await();
                    transactionService.reverseTransaction(original.transactionId());
                } catch (TransactionAlreadyReversedException expectedForLaterCallers) {
                    // fine: another call already committed the reversal
                } catch (Throwable t) {
                    unexpected.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }
        startLatch.countDown();
        assertThat(doneLatch.await(30, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        assertThat(unexpected).isEmpty();
        List<Transaction> reversals = transactionRepository.findAll().stream()
                .filter(t -> original.transactionId().equals(t.getReversalOfTransactionId()))
                .toList();
        assertThat(reversals).hasSize(1);
        assertThat(reversals.get(0).getTransactionType()).isEqualTo("REVERSAL");
        assertThat(transactionRepository.findById(original.transactionId()).orElseThrow().getStatus().name())
                .isEqualTo("REVERSED");
        assertThat(accountRepository.findByAccountRef("acct-a").orElseThrow().getBalanceMinor()).isEqualTo(10_000L);
    }

    // ---- M3: idempotency hash --------------------------------------------------------------

    @Test
    void sameKeyAndAmountsButDifferentTransactionTypeIsAConflictNotAReplay() {
        transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 100L, "USD", "typed", "TRANSFER"), "type-key-1");

        assertThatThrownBy(() -> transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 100L, "USD", "typed", "WITHDRAWAL_EXTERNAL"), "type-key-1"))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void aRowStoredWithTheLegacyHashStillReplaysForTheSameRequestAndTypeOnly() {
        // Simulates a transaction posted before the v2 hash existed.
        Transaction legacy = new Transaction(UUID.randomUUID(), "legacy-key-1",
                com.ledger.ledgerservice.domain.TransactionStatus.POSTED, "TRANSFER", "legacy",
                idempotencyHasher.legacyHash("acct-a", "acct-b", 100L, "USD"));
        transactionRepository.saveAndFlush(legacy);

        TransactionResponse replay = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 100L, "USD", "legacy retry"), "legacy-key-1");

        assertThat(replay.replay()).isTrue();
        assertThat(replay.transactionId()).isEqualTo(legacy.getId());
        assertThatThrownBy(() -> transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 100L, "USD", "legacy retry", "WITHDRAWAL_EXTERNAL"), "legacy-key-1"))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(accountRepository.findByAccountRef("acct-a").orElseThrow().getBalanceMinor()).isEqualTo(10_000L);
    }

    // ---- M4: shape checks and overflow -----------------------------------------------------

    @Test
    void selfTransfersAndNonPositiveAmountsAreRejectedForInProcessCallersToo() {
        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-a", 100L, "USD", "self"), "shape-1"))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", 0L, "USD", "zero"), "shape-2"))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-b", -1L, "USD", "negative"), "shape-3"))
                .isInstanceOf(InvalidRequestException.class);
        assertThat(transactionRepository.findAll()).isEmpty();
    }

    @Test
    void aCreditThatWouldOverflowTheBalanceFailsInsteadOfWrappingAround() {
        accountRepository.save(new Account(UUID.randomUUID(), "acct-near-max", "max", "USD",
                Long.MAX_VALUE - 50L, AccountStatus.ACTIVE, null));

        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("acct-a", "acct-near-max", 100L, "USD", "overflow"), "overflow-1"))
                .isInstanceOf(ArithmeticException.class);

        assertThat(accountRepository.findByAccountRef("acct-near-max").orElseThrow().getBalanceMinor())
                .isEqualTo(Long.MAX_VALUE - 50L);
        assertThat(accountRepository.findByAccountRef("acct-a").orElseThrow().getBalanceMinor()).isEqualTo(10_000L);
    }

    // ---- Low: list endpoint robustness -----------------------------------------------------

    @Test
    void listTransactionsRejectsAnUnknownStatusFilter() {
        assertThatThrownBy(() -> transactionService.listTransactions(null, "BOGUS", null, null))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void oneMalformedTransactionDoesNotBreakTheList() {
        TransactionResponse good = transactionService.postTransaction(new CreateTransactionRequest(
                "acct-a", "acct-b", 100L, "USD", "good"), "malformed-list-1");
        // A transaction row with no entries at all.
        Transaction orphan = new Transaction(UUID.randomUUID(), "malformed-list-orphan",
                com.ledger.ledgerservice.domain.TransactionStatus.POSTED, "TRANSFER", "orphan", "f".repeat(64));
        transactionRepository.saveAndFlush(orphan);

        List<TransactionSummaryResponse> results = transactionService.listTransactions(null, null, null, null);

        assertThat(results).extracting(TransactionSummaryResponse::transactionId)
                .contains(good.transactionId(), orphan.getId());
        TransactionSummaryResponse orphanSummary = results.stream()
                .filter(r -> r.transactionId().equals(orphan.getId())).findFirst().orElseThrow();
        assertThat(orphanSummary.debitAccountRef()).isNull();
        assertThat(orphanSummary.creditAccountRef()).isNull();
    }
}
