package com.ledger.ledgerservice;

import com.ledger.ledgerservice.api.error.ApiExceptionHandler;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.RefundCapExceededException;
import com.ledger.ledgerservice.service.ReversalBlockedException;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.service.TransactionService;
import com.ledger.ledgerservice.testsupport.BlockingSession;
import com.ledger.ledgerservice.testsupport.ProviderPostingFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.ledger.ledgerservice.testsupport.ProviderPostingFixture.CLEARING;
import static com.ledger.ledgerservice.testsupport.ProviderPostingFixture.REVENUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {"holds.enabled=false", "ledger.outbox.enabled=false"})
@ActiveProfiles("test")
class ReversalVsRefundIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired TransactionPoster poster;
    @Autowired TransactionService transactions;
    @Autowired IdempotencyHasher hasher;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    ProviderPostingFixture ledger;

    @BeforeEach
    void setUp() {
        ledger = new ProviderPostingFixture(poster, hasher, jdbc);
    }

    @Test
    void aReversalAndARefundOfOneChargeNeverBothWin() throws Exception {
        // Keeps revenue funded, so a loser is refused by the charge-row rule, not by the funds check.
        ledger.charge(10_000);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 50; i++) {
                UUID charge = ledger.charge(100);
                var barrier = new CyclicBarrier(2);
                Future<?> reversal = pool.submit(after(barrier, () -> transactions.reverseTransaction(charge)));
                Future<?> refund = pool.submit(after(barrier, () -> ledger.refund(charge, 1, "race-" + charge)));

                Throwable reversalFailure = failureOf(reversal);
                Throwable refundFailure = failureOf(refund);

                assertThat(reversalFailure == null).as("iteration %d: exactly one wins", i)
                        .isNotEqualTo(refundFailure == null);
                if (reversalFailure == null) {
                    assertThat(refundFailure).isInstanceOf(RefundCapExceededException.class);
                    assertThat(ledger.status(charge)).isEqualTo("REVERSED");
                    assertThat(ledger.refundedMinor(charge)).isZero();
                    assertThat(ledger.refundsOf(charge)).isZero();
                    assertThat(ledger.reversalsOf(charge)).isEqualTo(1);
                } else {
                    assertThat(reversalFailure).isInstanceOf(ReversalBlockedException.class);
                    assertThat(ledger.status(charge)).isEqualTo("POSTED");
                    assertThat(ledger.refundedMinor(charge)).isEqualTo(1);
                    assertThat(ledger.reversalsOf(charge)).isZero();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reversingARefundIsBlocked() {
        UUID charge = ledger.charge(1_000);
        UUID refund = ledger.refund(charge, 300, "rr-" + charge);

        assertThatThrownBy(() -> transactions.reverseTransaction(refund))
                .isInstanceOf(ReversalBlockedException.class);
        assertThat(ledger.status(refund)).isEqualTo("POSTED");
        assertThat(ledger.reversalsOf(refund)).isZero();
        assertThat(ledger.refundedMinor(charge)).isEqualTo(300);
    }

    @Test
    void reversingAPartlyRefundedChargeIsBlockedEvenWhenRevenueIsShort() {
        UUID charge = ledger.charge(ledger.balance(REVENUE) + 1_000);
        // Drain revenue so that the funds check would also refuse the reversal.
        ledger.post(REVENUE, CLEARING, ledger.balance(REVENUE) - 1, "TRANSFER", "drain-" + charge, PostingOptions.NONE);
        ledger.refund(charge, 1, "pr-" + charge);

        assertThatThrownBy(() -> transactions.reverseTransaction(charge))
                .isInstanceOf(ReversalBlockedException.class);
    }

    @Test
    void theReservedReversalKeyCannotBypassTheRule() {
        UUID charge = ledger.charge(800);
        ledger.refund(charge, 1, "bypass-" + charge);

        assertThatThrownBy(() -> ledger.post(REVENUE, CLEARING, 800, "REVERSAL",
                TransactionService.ADMIN_REVERSAL_KEY_PREFIX + charge, PostingOptions.NONE))
                .isInstanceOf(ReversalBlockedException.class);
        assertThat(ledger.status(charge)).isEqualTo("POSTED");
        assertThat(ledger.reversalsOf(charge)).isZero();
    }

    @Test
    void linkingAnEarlierUnlinkedReversalIsBlockedOnceTheChargeHasARefund() {
        UUID charge = ledger.charge(600);
        ledger.refund(charge, 1, "link-" + charge);
        unlinkedReversalOf(charge, 600);

        assertThatThrownBy(() -> transactions.reverseTransaction(charge))
                .isInstanceOf(ReversalBlockedException.class);
        assertThat(ledger.status(charge)).isEqualTo("POSTED");
        assertThat(ledger.reversalsOf(charge)).isZero();
    }

    /**
     * The late-link path takes no account locks, so the row lock on the charge is its only guard
     * against a refund that has not committed yet.
     */
    @Test
    void linkingWaitsForAnUncommittedRefundAndThenRefuses() throws Exception {
        UUID charge = ledger.charge(600);
        unlinkedReversalOf(charge, 600);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (var refundInFlight = new BlockingSession(dataSource)) {
            refundInFlight.run("UPDATE transactions SET refunded_minor = 1 WHERE id = ?", charge);
            Future<?> reversal = pool.submit(() -> transactions.reverseTransaction(charge));
            refundInFlight.awaitBlocked(reversal);
            refundInFlight.commit();

            assertThat(failureOf(reversal)).isInstanceOf(ReversalBlockedException.class);
            assertThat(ledger.status(charge)).isEqualTo("POSTED");
            assertThat(ledger.reversalsOf(charge)).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    /** A mirrored reversal posted earlier under the reserved key but never linked to its original. */
    private void unlinkedReversalOf(UUID charge, long amountMinor) {
        UUID unlinked = ledger.post(REVENUE, CLEARING, amountMinor, "REVERSAL", "unlinked-" + charge,
                PostingOptions.NONE);
        jdbc.update("UPDATE transactions SET idempotency_key = ? WHERE id = ?",
                TransactionService.ADMIN_REVERSAL_KEY_PREFIX + charge, unlinked);
    }

    @Test
    void aBlockedReversalIsAConflictOverHttp() {
        var response = new ApiExceptionHandler()
                .handleReversalBlocked(new ReversalBlockedException(UUID.randomUUID()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    private static Callable<Object> after(CyclicBarrier barrier, Callable<?> call) {
        return () -> {
            barrier.await(30, TimeUnit.SECONDS);
            return call.call();
        };
    }

    private static Throwable failureOf(Future<?> future) throws Exception {
        try {
            future.get(60, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }
}
