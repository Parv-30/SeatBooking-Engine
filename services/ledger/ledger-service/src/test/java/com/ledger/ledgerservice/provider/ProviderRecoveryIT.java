package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.testsupport.ProviderPostingFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;

/** Crashes, lost leases and several workers: every payment finishes once. */
class ProviderRecoveryIT extends ProviderITBase {

    @Autowired TransactionPoster poster;
    @Autowired IdempotencyHasher hasher;

    private void crashAt(String point) {
        doThrow(new IllegalStateException("crash at " + point)).when(crashHooks).at(eq(point), any());
    }

    private void assertDoneOnce(UUID id) {
        assertThat(status(id)).isEqualTo("SUCCEEDED");
        assertThat(postingsUnder(id)).isEqualTo(1);
        assertThat(webhooksFor(id)).isEqualTo(1);
        assertThat(GATEWAY.performed()).filteredOn(key -> key.startsWith(id.toString()))
                .containsExactly(id + ":authorize:1", id + ":capture:1");
    }

    /** After the row commit, around each gateway call, and before the posting. */
    @ParameterizedTest
    @ValueSource(strings = {"created", "after-authorize", "after-capture", "before-posting"})
    void aCrashAnywhereIsRecovered(String point) {
        gatewayWorks();
        crashAt(point);

        HttpResponse<String> response = create("k", createBody(REFERENCE, 45000));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        UUID id = UUID.fromString(field(response, "paymentId"));
        assertThat(field(response, "status")).isEqualTo("processing");
        assertThat(postingsUnder(id)).isZero();

        doNothing().when(crashHooks).at(any(), any());
        // The dead worker's claim has to run out first.
        sweep.sweepDue();
        assertThat(status(id)).isNotEqualTo("SUCCEEDED");
        makeAllDue();
        sweep.sweepDue();

        assertDoneOnce(id);
    }

    @Test
    void aClaimKeepsOtherSweepsAwayUntilItRunsOut() {
        gatewayWorks();
        UUID id = newPayment(REFERENCE);
        makeAllDue();

        assertThat(store.claimDue(20)).containsExactly(id);
        assertThat(sweep.sweepDue()).isZero();
        assertThat(GATEWAY.requests()).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM provider_payment WHERE next_attempt_at "
                + "BETWEEN now() + interval '25 seconds' AND now() + interval '30 seconds'")).isEqualTo(1);

        makeAllDue();
        assertThat(sweep.sweepDue()).isEqualTo(1);
        assertDoneOnce(id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"authorize", "capture"})
    void aWorkerThatOutlivesItsClaimChangesNothing(String operation) throws Exception {
        gatewayWorks();
        UUID id = newPayment(REFERENCE);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        GATEWAY.beforeApply(key -> {
            if (key.contains(":" + operation + ":") && first.getAndSet(false)) {
                inFlight.countDown();
                await(release);
            }
        });
        CompletableFuture<Void> slow = CompletableFuture.runAsync(() -> {
            while (driver.advance(id)) {
                // until it cannot go on
            }
        });
        assertThat(inFlight.await(5, TimeUnit.SECONDS)).isTrue();

        makeAllDue();
        sweep.sweepDue();
        assertThat(status(id)).isEqualTo("SUCCEEDED");
        release.countDown();
        slow.get(10, TimeUnit.SECONDS);

        assertDoneOnce(id);
    }

    @Test
    void manyWorkersOnOnePaymentDoEachStepOnce() {
        gatewayWorks();
        for (int round = 0; round < 10; round++) {
            UUID id = newPayment("ref-" + round);
            List<Callable<?>> workers = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                workers.add(() -> {
                    while (driver.advance(id)) {
                        // until it cannot go on
                    }
                    return null;
                });
            }

            assertThat(race(workers)).allMatch(r -> r == null);

            assertDoneOnce(id);
        }
    }

    @Test
    void twoSweepsOverFiftyPaymentsGiveFiftyPostings() {
        gatewayWorks();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            ids.add(newPayment("ref-" + i));
        }
        makeAllDue();
        Callable<Integer> replica = () -> {
            int total = 0;
            for (int claimed = sweep.sweepDue(); claimed > 0; claimed = sweep.sweepDue()) {
                total += claimed;
            }
            return total;
        };

        List<Object> claimed = race(List.of(replica, replica));

        assertThat(claimed).allMatch(r -> r instanceof Integer);
        assertThat((int) claimed.get(0) + (int) claimed.get(1)).isEqualTo(50);
        ids.forEach(this::assertDoneOnce);
    }

    /** Resolve races the card step: money is never taken for a payment reported as failed. */
    @Test
    void resolveAgainstTheCardStepNeverFailsACapturedPayment() {
        gatewayWorks();
        int failed = 0;
        int rounds = 60;
        for (int round = 0; round < rounds; round++) {
            String reference = "ref-" + round;
            UUID id = newPayment(reference);
            // From resolve well ahead of the card step to well behind it.
            int head = (round % 21 - 10) * 3;

            List<Object> results = race(List.of(
                    () -> {
                        Thread.sleep(Math.max(0, head));
                        while (driver.advance(id)) {
                            // until it cannot go on
                        }
                        return "driven";
                    },
                    () -> {
                        Thread.sleep(Math.max(0, -head));
                        return resolve(reference, "r").statusCode();
                    }));

            assertThat(results).as(reference).containsExactly("driven", 200);
            makeAllDue();
            sweep.sweepDue();
            long captured = GATEWAY.performed().stream().filter(k -> k.startsWith(id + ":capture:")).count();
            if (status(id).equals("FAILED")) {
                failed++;
                assertThat(captured).as(reference).isZero();
                assertThat(postingsUnder(id)).isZero();
            } else {
                assertThat(status(id)).as(reference).isEqualTo("SUCCEEDED");
                assertThat(captured).isEqualTo(1);
                assertThat(postingsUnder(id)).isEqualTo(1);
            }
            assertThat(webhooksFor(id)).isEqualTo(1);
        }
        assertThat(failed).as("resolve won some rounds and lost some").isBetween(1, rounds - 1);
    }

    @Test
    void aPaymentIsGivenUpAfterTwentyFailedPostingAttempts() {
        gatewayWorks();
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        driver.advance(id);
        assertThat(status(id)).isEqualTo("CAPTURED");
        double alerts = alerts("CAPTURE_GIVEN_UP");
        jdbc.execute("CREATE OR REPLACE FUNCTION test_crash() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'crash'; END $$");
        jdbc.execute("CREATE TRIGGER test_crash BEFORE INSERT ON webhook_event "
                + "FOR EACH ROW EXECUTE FUNCTION test_crash()");
        try {
            for (int attempt = 1; attempt <= 19; attempt++) {
                makeAllDue();
                sweep.sweepDue();
                assertThat(status(id)).as("attempt %d", attempt).isEqualTo("CAPTURED");
                assertThat(column(id, "attempts")).isEqualTo(Integer.toString(attempt));
            }
            // The wait grows to 30 seconds, less up to a quarter of jitter.
            assertThat(count("SELECT COUNT(*) FROM provider_payment WHERE next_attempt_at "
                    + "BETWEEN now() + interval '21 seconds' AND now() + interval '30 seconds'")).isEqualTo(1);
            makeAllDue();
            sweep.sweepDue();
        } finally {
            jdbc.execute("DROP TRIGGER test_crash ON webhook_event");
        }

        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(postingsUnder(id)).isZero();
        assertThat(alerts("CAPTURE_GIVEN_UP")).isEqualTo(alerts + 1);
    }

    @Test
    void aFrozenAccountGivesTheCaptureUpWithAnAlert() {
        gatewayWorks();
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_ref = ?", REVENUE);
        double alerts = alerts("CAPTURE_GIVEN_UP");

        HttpResponse<String> response = create("k", createBody(REFERENCE, 45000));

        UUID id = UUID.fromString(field(response, "paymentId"));
        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(alerts("CAPTURE_GIVEN_UP")).isEqualTo(alerts + 1);
    }

    @Test
    void aConflictingLedgerKeyIsRetriedEverMoreSlowlyAndNeverGivenUp() {
        gatewayWorks();
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        driver.advance(id);
        new ProviderPostingFixture(poster, hasher, jdbc).post(CLEARING, REVENUE, 999, "CHARGE", "pay:" + id,
                PostingOptions.charging("someone-else", "{}"));

        for (int attempt = 1; attempt <= 25; attempt++) {
            makeAllDue();
            sweep.sweepDue();
        }

        assertThat(status(id)).isEqualTo("CAPTURED");
        assertThat(count("SELECT COUNT(*) FROM provider_payment WHERE next_attempt_at "
                + "> now() + interval '200 seconds'")).isEqualTo(1);
        assertThat(webhooksFor(id)).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
