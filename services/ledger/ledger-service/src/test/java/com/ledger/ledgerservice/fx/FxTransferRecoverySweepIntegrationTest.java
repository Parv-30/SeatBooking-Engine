package com.ledger.ledgerservice.fx;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import com.ledger.ledgerservice.service.TransactionService;
import com.ledger.ledgerservice.testsupport.StubHoldsService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
// The scheduled trigger is disabled: each test calls sweep.run() itself, and a background run
// could otherwise process a staged row first and make the assertions timing-dependent.
@SpringBootTest(properties = {"fx.transfer-sweep.stuck-threshold-ms=1000", "fx.transfer-sweep.enabled=false"})
@ActiveProfiles("test")
class FxTransferRecoverySweepIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    static HttpServer stubFxService;
    static HttpServer stubHoldsService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);

        stubHoldsService = StubHoldsService.startAlwaysZero(registry);

        stubFxService = HttpServer.create(new InetSocketAddress(0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            String body = "{\"quoteId\":\"" + UUID.randomUUID() + "\","
                    + "\"rateUsed\":0.92000000,\"expiresAt\":\"2099-01-01T00:00:00Z\",\"stale\":false}";
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubFxService.start();
        registry.add("fx.base-url", () -> "http://localhost:" + stubFxService.getAddress().getPort());
    }

    @Autowired
    FxTransferRecoverySweep sweep;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    PendingFxTransferRepository pendingFxTransferRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    CrossCurrencyTransferPoster poster;

    @Autowired
    TransactionService transactionService;

    @Autowired
    TransactionRepository transactionRepository;

    @Test
    void sweepResolvesARowStuckInLeg1PostedByPostingLeg2() {
        accountRepository.save(new Account(UUID.randomUUID(), "fx-sweep-source", null, "USD",
                100_000L, AccountStatus.ACTIVE, null));
        accountRepository.save(new Account(UUID.randomUUID(), "fx-sweep-dest", null, "EUR",
                0L, AccountStatus.ACTIVE, null));
        // fx-clearing-USD/EUR are fixed account refs seeded by the V4 migration (which now runs
        // against every Testcontainers Postgres instance, including this one), so they may
        // already exist -- only seed them if they don't, matching the guard used by the other
        // @Test in this class.
        if (accountRepository.findByAccountRef("fx-clearing-USD").isEmpty()) {
            accountRepository.save(new Account(UUID.randomUUID(), "fx-clearing-USD", null, "USD",
                    0L, AccountStatus.ACTIVE, null));
        }
        if (accountRepository.findByAccountRef("fx-clearing-EUR").isEmpty()) {
            accountRepository.save(new Account(UUID.randomUUID(), "fx-clearing-EUR", null, "EUR",
                    0L, AccountStatus.ACTIVE, null));
        }

        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), "sweep-test-1",
                UUID.randomUUID(), "fx-sweep-source", "fx-sweep-dest", 10_000L,
                new BigDecimal("0.92000000"), 9_200L, Instant.now().plusSeconds(60));
        pendingFxTransferRepository.save(transfer);
        poster.postLeg1(transfer.getId());

        // Backdate updated_at past the stuck threshold, simulating a crash between leg 1 and leg 2.
        jdbcTemplate.update("UPDATE pending_fx_transfers SET updated_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minus(1, ChronoUnit.HOURS)), transfer.getId());

        sweep.run();

        PendingFxTransfer resolved = pendingFxTransferRepository.findById(transfer.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(PendingFxTransferStatus.COMPLETED);

        Account dest = accountRepository.findByAccountRef("fx-sweep-dest").orElseThrow();
        assertThat(dest.getBalanceMinor()).isEqualTo(9_200L);
    }

    @Test
    void sweepResolvesARowStuckInCompensatingByReplayingCompensation() {
        accountRepository.save(new Account(UUID.randomUUID(), "fx-sweep-comp-source", null, "USD",
                100_000L, AccountStatus.ACTIVE, null));
        // fx-clearing-USD is a fixed account ref (from fx.clearing-accounts config), so it may
        // already have been created by another @Test in this class sharing the same static
        // container -- only seed it if it doesn't exist yet.
        if (accountRepository.findByAccountRef("fx-clearing-USD").isEmpty()) {
            accountRepository.save(new Account(UUID.randomUUID(), "fx-clearing-USD", null, "USD",
                    0L, AccountStatus.ACTIVE, null));
        }

        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), "sweep-test-2",
                UUID.randomUUID(), "fx-sweep-comp-source", "fx-sweep-comp-dest", 5_000L,
                new BigDecimal("0.92000000"), 4_600L, Instant.now().plusSeconds(60));
        pendingFxTransferRepository.save(transfer);
        poster.postLeg1(transfer.getId());
        // Simulate a crash inside compensate() itself: mark COMPENSATING but never finish,
        // leaving leg 1's debit still standing (per Task 9's own report, this is the state
        // the sweep must be able to recover, not just PENDING/LEG1_POSTED).
        poster.compensate(transfer.getId());

        jdbcTemplate.update("UPDATE pending_fx_transfers SET status = 'COMPENSATING', updated_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minus(1, ChronoUnit.HOURS)), transfer.getId());

        sweep.run();

        PendingFxTransfer resolved = pendingFxTransferRepository.findById(transfer.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(PendingFxTransferStatus.COMPENSATED);

        Account source = accountRepository.findByAccountRef("fx-sweep-comp-source").orElseThrow();
        // The debit-then-compensate round trip should net to zero change on the source account,
        // and the sweep's replay via compensate()'s deterministic idempotency key must not
        // double-reverse it.
        assertThat(source.getBalanceMinor()).isEqualTo(100_000L);
    }

    // ---- C4: crash after leg 2 committed, quote expired by the time the sweep runs -------------

    @Test
    void sweepCompletesARowWhoseLeg2CommittedBeforeTheCrashEvenAfterTheQuoteExpired() {
        seedIfAbsent("fx-sweep-c4-source", "USD", 100_000L, AccountStatus.ACTIVE);
        seedIfAbsent("fx-sweep-c4-dest", "EUR", 0L, AccountStatus.ACTIVE);
        seedClearingAccounts();

        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), "sweep-c4-1",
                UUID.randomUUID(), "fx-sweep-c4-source", "fx-sweep-c4-dest", 10_000L,
                new BigDecimal("0.92000000"), 9_200L, Instant.now().minusSeconds(120));
        pendingFxTransferRepository.save(transfer);
        poster.postLeg1(transfer.getId());
        // Leg 2 commits, then the process dies before the row is marked COMPLETED.
        transactionService.postTransaction(
                new CreateTransactionRequest("fx-clearing-EUR", "fx-sweep-c4-dest", 9_200L, "EUR",
                        "fx-transfer-leg2"),
                "fx-leg2-" + transfer.getId());
        backdate(transfer.getId());

        sweep.run();

        PendingFxTransfer resolved = pendingFxTransferRepository.findById(transfer.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(PendingFxTransferStatus.COMPLETED);
        assertThat(transactionRepository.findByIdempotencyKey("fx-compensate-" + transfer.getId())).isEmpty();
        // Destination paid once and the source NOT refunded: no money created.
        assertThat(balance("fx-sweep-c4-dest")).isEqualTo(9_200L);
        assertThat(balance("fx-sweep-c4-source")).isEqualTo(90_000L);
    }

    @Test
    void sweepCompensatesALeg1PostedRowWhoseQuoteExpiredWithNoLeg2() {
        seedIfAbsent("fx-sweep-exp-source", "USD", 100_000L, AccountStatus.ACTIVE);
        seedIfAbsent("fx-sweep-exp-dest", "EUR", 0L, AccountStatus.ACTIVE);
        seedClearingAccounts();

        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), "sweep-exp-1",
                UUID.randomUUID(), "fx-sweep-exp-source", "fx-sweep-exp-dest", 10_000L,
                new BigDecimal("0.92000000"), 9_200L, Instant.now().minusSeconds(120));
        pendingFxTransferRepository.save(transfer);
        poster.postLeg1(transfer.getId());
        backdate(transfer.getId());

        sweep.run();

        PendingFxTransfer resolved = pendingFxTransferRepository.findById(transfer.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(PendingFxTransferStatus.COMPENSATED);
        assertThat(resolved.getErrorMessage()).contains("FxQuoteExpired");
        assertThat(balance("fx-sweep-exp-source")).isEqualTo(100_000L);
        assertThat(balance("fx-sweep-exp-dest")).isEqualTo(0L);
    }

    // ---- H5: PENDING rows must reach a terminal state ------------------------------------------

    @Test
    void sweepMarksAnExpiredPendingRowFailedWithoutPostingLeg1() {
        seedIfAbsent("fx-sweep-h5-exp-source", "USD", 100_000L, AccountStatus.ACTIVE);
        seedIfAbsent("fx-sweep-h5-exp-dest", "EUR", 0L, AccountStatus.ACTIVE);
        seedClearingAccounts();

        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), "sweep-h5-expired",
                UUID.randomUUID(), "fx-sweep-h5-exp-source", "fx-sweep-h5-exp-dest", 10_000L,
                new BigDecimal("0.92000000"), 9_200L, Instant.now().minusSeconds(120));
        pendingFxTransferRepository.save(transfer);
        backdate(transfer.getId());

        sweep.run();

        PendingFxTransfer resolved = pendingFxTransferRepository.findById(transfer.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(PendingFxTransferStatus.FAILED);
        assertThat(transactionRepository.findByIdempotencyKey("fx-leg1-" + transfer.getId())).isEmpty();
        assertThat(balance("fx-sweep-h5-exp-source")).isEqualTo(100_000L);
    }

    @Test
    void sweepMarksAPendingRowFailedOnAPermanentLeg1Error() {
        seedIfAbsent("fx-sweep-h5-poor-source", "USD", 100L, AccountStatus.ACTIVE);
        seedIfAbsent("fx-sweep-h5-poor-dest", "EUR", 0L, AccountStatus.ACTIVE);
        seedClearingAccounts();

        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), "sweep-h5-poor",
                UUID.randomUUID(), "fx-sweep-h5-poor-source", "fx-sweep-h5-poor-dest", 10_000L,
                new BigDecimal("0.92000000"), 9_200L, Instant.now().plusSeconds(600));
        pendingFxTransferRepository.save(transfer);
        backdate(transfer.getId());

        sweep.run();

        PendingFxTransfer resolved = pendingFxTransferRepository.findById(transfer.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(PendingFxTransferStatus.FAILED);
        assertThat(resolved.getErrorMessage()).contains("InsufficientFunds");
        assertThat(balance("fx-sweep-h5-poor-source")).isEqualTo(100L);

        // A FAILED row is terminal: a later sweep leaves it alone.
        backdate(transfer.getId());
        sweep.run();
        assertThat(pendingFxTransferRepository.findById(transfer.getId()).orElseThrow().getStatus())
                .isEqualTo(PendingFxTransferStatus.FAILED);
    }

    @Test
    void sweepAdoptsALeg1ThatCommittedBeforeTheStatusSave() {
        seedIfAbsent("fx-sweep-adopt-source", "USD", 100_000L, AccountStatus.ACTIVE);
        seedIfAbsent("fx-sweep-adopt-dest", "EUR", 0L, AccountStatus.ACTIVE);
        seedClearingAccounts();

        // Quote already expired: before the fix the sweep would have either posted leg 1 again
        // (harmless replay) or, with an expiry check, marked FAILED and stranded the debit.
        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), "sweep-adopt-1",
                UUID.randomUUID(), "fx-sweep-adopt-source", "fx-sweep-adopt-dest", 10_000L,
                new BigDecimal("0.92000000"), 9_200L, Instant.now().minusSeconds(120));
        pendingFxTransferRepository.save(transfer);
        transactionService.postTransaction(
                new CreateTransactionRequest("fx-sweep-adopt-source", "fx-clearing-USD", 10_000L, "USD",
                        "fx-transfer-leg1"),
                "fx-leg1-" + transfer.getId());
        backdate(transfer.getId());

        sweep.run();
        assertThat(pendingFxTransferRepository.findById(transfer.getId()).orElseThrow().getStatus())
                .isEqualTo(PendingFxTransferStatus.LEG1_POSTED);

        // Next run: quote expired and no leg 2, so leg 1 is compensated -- never stranded.
        backdate(transfer.getId());
        sweep.run();
        assertThat(pendingFxTransferRepository.findById(transfer.getId()).orElseThrow().getStatus())
                .isEqualTo(PendingFxTransferStatus.COMPENSATED);
        assertThat(balance("fx-sweep-adopt-source")).isEqualTo(100_000L);
    }

    private void seedIfAbsent(String ref, String currency, long balance, AccountStatus status) {
        if (accountRepository.findByAccountRef(ref).isEmpty()) {
            accountRepository.save(new Account(UUID.randomUUID(), ref, null, currency, balance, status, null));
        }
    }

    private void seedClearingAccounts() {
        seedIfAbsent("fx-clearing-USD", "USD", 0L, AccountStatus.ACTIVE);
        seedIfAbsent("fx-clearing-EUR", "EUR", 0L, AccountStatus.ACTIVE);
    }

    private long balance(String ref) {
        return accountRepository.findByAccountRef(ref).orElseThrow().getBalanceMinor();
    }

    private void backdate(UUID id) {
        jdbcTemplate.update("UPDATE pending_fx_transfers SET updated_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minus(1, ChronoUnit.HOURS)), id);
    }
}
