package com.ledger.ledgerservice;

import com.ledger.ledgerservice.service.IdempotencyConflictException;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.RefundCapExceededException;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.testsupport.BlockingSession;
import com.ledger.ledgerservice.testsupport.ProviderPostingFixture;
import org.junit.jupiter.api.BeforeEach;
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

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static com.ledger.ledgerservice.testsupport.ProviderPostingFixture.CLEARING;
import static com.ledger.ledgerservice.testsupport.ProviderPostingFixture.REVENUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {"holds.enabled=false", "ledger.outbox.enabled=false"})
@ActiveProfiles("test")
class RefundCapConcurrencyIT {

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
    @Autowired IdempotencyHasher hasher;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    ProviderPostingFixture ledger;

    @BeforeEach
    void setUp() {
        ledger = new ProviderPostingFixture(poster, hasher, jdbc);
    }

    @Test
    void concurrentRefundsNeverExceedTheCharge() throws Exception {
        long clearingBefore = ledger.balance(CLEARING);
        long revenueBefore = ledger.balance(REVENUE);
        UUID charge = ledger.charge(45_000);

        List<Future<UUID>> results = race(10, i -> () -> ledger.refund(charge, 9_000, "cap-" + charge + "-" + i));

        int succeeded = 0;
        int capped = 0;
        for (Future<UUID> result : results) {
            try {
                result.get();
                succeeded++;
            } catch (ExecutionException e) {
                assertThat(e.getCause()).isInstanceOf(RefundCapExceededException.class);
                capped++;
            }
        }
        assertThat(succeeded).isEqualTo(5);
        assertThat(capped).isEqualTo(5);
        assertThat(ledger.refundedMinor(charge)).isEqualTo(45_000);
        assertThat(ledger.refundsOf(charge)).isEqualTo(5);
        assertThat(ledger.balance(CLEARING)).isEqualTo(clearingBefore);
        assertThat(ledger.balance(REVENUE)).isEqualTo(revenueBefore);
    }

    @Test
    void concurrentRetriesOfOneFullRefundPostOnceAndAllSeeIt() throws Exception {
        for (int round = 0; round < 10; round++) {
            UUID charge = ledger.charge(700);
            String key = "rfnd:" + UUID.randomUUID();

            List<Future<UUID>> results = race(4, i -> () -> ledger.refund(charge, 700, key));

            UUID first = results.get(0).get();
            for (Future<UUID> result : results) {
                assertThat(result.get()).isEqualTo(first);
            }
            assertThat(ledger.refundsOf(charge)).isEqualTo(1);
            assertThat(ledger.refundedMinor(charge)).isEqualTo(700);
        }
    }

    @Test
    void chargeAndRefundRowsCarryReferenceMetadataAndLink() {
        UUID charge = ledger.charge(1_000);
        UUID refund = ledger.refund(charge, 400, "meta-" + charge);

        var chargeRow = jdbc.queryForMap("SELECT reference, metadata ->> 'bookingId' AS booking, charged_minor, "
                + "refunded_minor, refund_of_transaction_id FROM transactions WHERE id = ?", charge);
        assertThat(chargeRow.get("reference")).isEqualTo(chargeRow.get("booking")).asString().startsWith("booking-");
        assertThat(chargeRow.get("charged_minor")).isEqualTo(1_000L);
        assertThat(chargeRow.get("refunded_minor")).isEqualTo(400L);
        assertThat(chargeRow.get("refund_of_transaction_id")).isNull();

        var refundRow = jdbc.queryForMap("SELECT reference, metadata ->> 'correlationId' AS correlation, "
                + "charged_minor, refunded_minor, refund_of_transaction_id FROM transactions WHERE id = ?", refund);
        assertThat(refundRow.get("reference")).isEqualTo("refund-ref-meta-" + charge);
        assertThat(refundRow.get("correlation")).isEqualTo("c-1");
        assertThat(refundRow.get("charged_minor")).isNull();
        assertThat(refundRow.get("refunded_minor")).isEqualTo(0L);
        assertThat(refundRow.get("refund_of_transaction_id")).isEqualTo(charge);
    }

    @Test
    void anOverRefundIsRefusedAsCapExceededEvenWhenRevenueIsShort() {
        UUID charge = ledger.charge(500);
        long moreThanRevenueHolds = ledger.balance(REVENUE) + 1;

        assertThatThrownBy(() -> ledger.refund(charge, moreThanRevenueHolds, "short-" + charge))
                .isInstanceOf(RefundCapExceededException.class);
        assertThat(ledger.refundedMinor(charge)).isZero();
        assertThat(ledger.refundsOf(charge)).isZero();
    }

    @Test
    void onlyAPostedProviderChargeCanBeRefunded() {
        UUID charge = ledger.charge(1_000);
        UUID refund = ledger.refund(charge, 100, "target-" + charge);
        // Typed CHARGE but not posted as one: no charged_minor, so nothing is refundable.
        UUID untracked = ledger.post(CLEARING, REVENUE, 100, "CHARGE", "plain-" + charge, PostingOptions.NONE);

        for (UUID target : List.of(refund, untracked, UUID.randomUUID())) {
            assertThatThrownBy(() -> ledger.refund(target, 1, "bad-" + target))
                    .isInstanceOf(RefundCapExceededException.class);
        }
    }

    @Test
    void aKeyReusedForAnotherChargeOrAmountIsAConflict() {
        UUID chargeA = ledger.charge(1_000);
        UUID chargeB = ledger.charge(1_000);
        String key = "reuse-" + chargeA;
        UUID refund = ledger.refund(chargeA, 400, key);

        assertThat(ledger.refund(chargeA, 400, key)).isEqualTo(refund);
        assertThatThrownBy(() -> ledger.refund(chargeB, 400, key)).isInstanceOf(IdempotencyConflictException.class);
        assertThatThrownBy(() -> ledger.refund(chargeA, 401, key)).isInstanceOf(IdempotencyConflictException.class);
        assertThat(ledger.refundedMinor(chargeA)).isEqualTo(400);
        assertThat(ledger.refundedMinor(chargeB)).isZero();
    }

    @Test
    void aPlainPostingAndAProviderPostingNeverReplayEachOther() {
        UUID charge = ledger.charge(1_000);
        String claimed = "claimed-" + charge;
        ledger.post(REVENUE, CLEARING, 100, "REFUND", claimed, PostingOptions.NONE);
        assertThatThrownBy(() -> ledger.refund(charge, 100, claimed))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(ledger.refundedMinor(charge)).isZero();

        String refundKey = "as-plain-" + charge;
        ledger.refund(charge, 100, refundKey);
        assertThatThrownBy(() -> ledger.post(REVENUE, CLEARING, 100, "REFUND", refundKey, PostingOptions.NONE))
                .isInstanceOf(IdempotencyConflictException.class);

        PostingOptions charging = PostingOptions.charging("ref", "{}");
        String plainKey = "plain-first-" + charge;
        ledger.post(CLEARING, REVENUE, 100, "CHARGE", plainKey, PostingOptions.NONE);
        assertThatThrownBy(() -> ledger.post(CLEARING, REVENUE, 100, "CHARGE", plainKey, charging))
                .isInstanceOf(IdempotencyConflictException.class);

        String chargeKey = "charge-first-" + charge;
        UUID posted = ledger.post(CLEARING, REVENUE, 100, "CHARGE", chargeKey, charging);
        assertThat(ledger.post(CLEARING, REVENUE, 100, "CHARGE", chargeKey, charging)).isEqualTo(posted);
        assertThatThrownBy(() -> ledger.post(CLEARING, REVENUE, 100, "CHARGE", chargeKey, PostingOptions.NONE))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    /** The second lookup, after the account locks, applies the same rule as the first. */
    @Test
    void aKeyClaimedWhileARefundWaitsForTheAccountLocksIsAConflict() throws Exception {
        UUID charge = ledger.charge(1_000);
        String key = "late-claim-" + charge;
        var pool = Executors.newSingleThreadExecutor();
        try (var other = new BlockingSession(dataSource)) {
            other.run("SELECT 1 FROM accounts WHERE account_ref = ? FOR UPDATE", REVENUE);
            Future<UUID> refund = pool.submit(() -> ledger.refund(charge, 100, key));
            other.awaitBlocked(refund);
            other.run("INSERT INTO transactions (id, idempotency_key, transaction_type, request_payload_hash) "
                            + "VALUES (?, ?, 'REFUND', ?)",
                    UUID.randomUUID(), key, hasher.hash(REVENUE, CLEARING, 100, "INR", "REFUND"));
            other.commit();

            assertThatThrownBy(() -> refund.get(60, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IdempotencyConflictException.class);
            assertThat(ledger.refundedMinor(charge)).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    private static <T> List<Future<T>> race(int threads, IntFunction<Callable<T>> task) throws InterruptedException {
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        List<Future<T>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Callable<T> call = task.apply(i);
            results.add(pool.submit(() -> {
                start.await();
                return call.call();
            }));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        return results;
    }
}
