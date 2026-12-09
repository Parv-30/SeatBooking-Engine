package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;

/** Money that was taken or held for a payment that will not be posted goes back (RFC 0002 5.5). */
class ProviderVoidIT extends ProviderITBase {

    private long successes(UUID id) {
        return GATEWAY.performed().stream()
                .filter(k -> k.startsWith(id + ":void:") || k.startsWith(id + ":void-refund:")).count();
    }

    private void assertReturned(UUID id) {
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(column(id, "failure_code")).isEqualTo("LEDGER_UNRECOVERABLE");
        assertThat(column(id, "auth_void_status")).isEqualTo("DONE");
        assertThat(successes(id)).isEqualTo(1);
        assertThat(webhooksOfType(id, "payment.failed")).isEqualTo(1);
        assertThat(postingsUnder(id)).isZero();
    }

    /** Twenty refused voids. */
    private UUID escalated(String reference) {
        UUID id = voidPending(reference);
        GATEWAY.scenario("void", Scenario.DECLINE);
        IntStream.range(0, 20).forEach(i -> sweepAgain());
        assertThat(status(id)).isEqualTo("VOID_ESCALATED");
        GATEWAY.scenario("void", Scenario.SUCCESS);
        return id;
    }

    @Test
    void voidsAndFails() {
        gatewayWorks();
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_ref = ?", REVENUE);
        UUID id = UUID.fromString(field(create("k", createBody(REFERENCE, 45000)), "paymentId"));
        assertThat(status(id)).isEqualTo("VOID_PENDING");

        sweepAgain();

        assertReturned(id);
        assertThat(GATEWAY.performed()).containsExactly(id + ":authorize:1", id + ":capture:1", id + ":void:1");
        assertThat(GATEWAY.chargeStatuses(id)).containsExactly("VOIDED");
        assertThat(webhooksFor(id)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM webhook_event WHERE body LIKE '%LEDGER_UNRECOVERABLE%' "
                + "AND body LIKE '%\"attention\":false%'")).isEqualTo(1);
        // Finished: nothing is left to claim.
        makeAllDue();
        assertThat(sweep.sweepDue()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"VOID", "REFUND"})
    void crashDuringVoid(String mode) {
        UUID id = voidPending(REFERENCE);
        jdbc.update("UPDATE provider_payment SET void_mode = ? WHERE payment_id = ?", mode, id);
        doThrow(new IllegalStateException("crash")).when(crashHooks).at(eq("after-void-call"), any());

        sweepAgain();
        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(successes(id)).isEqualTo(1);

        doNothing().when(crashHooks).at(any(), any());
        // The dead worker's claim has to run out first.
        assertThat(sweep.sweepDue()).isZero();
        sweepAgain();

        assertReturned(id);
    }

    @Test
    void escalates() {
        UUID id = voidPending(REFERENCE);
        GATEWAY.scenario("void", Scenario.DECLINE);
        double alerts = alerts("VOID_ESCALATED");

        IntStream.range(0, 19).forEach(i -> sweepAgain());
        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(column(id, "attempts")).isEqualTo("19");
        // The wait grows to 5 minutes, less up to a quarter of jitter.
        assertThat(count("SELECT COUNT(*) FROM provider_payment WHERE next_attempt_at "
                + "BETWEEN now() + interval '220 seconds' AND now() + interval '300 seconds'")).isEqualTo(1);
        sweepAgain();

        assertThat(status(id)).isEqualTo("VOID_ESCALATED");
        assertThat(alerts("VOID_ESCALATED")).isEqualTo(alerts + 1);
        assertThat(webhooksOfType(id, "payment.attention")).isEqualTo(1);
        assertThat(webhooksFor(id)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM webhook_event WHERE body LIKE '%\"attention\":true%' "
                + "AND body LIKE '%\"status\":\"processing\"%'")).isEqualTo(1);
        assertThat(get("/v1/payments/" + id).body()).contains("\"attention\":true", "\"status\":\"processing\"");
        int requests = GATEWAY.requests().size();
        makeAllDue();
        assertThat(sweep.sweepDue()).isZero();
        voids.advance(id);
        assertThat(GATEWAY.requests()).hasSize(requests);
        assertThat(successes(id)).isZero();
        assertThat(postingsUnder(id)).isZero();
    }

    @Test
    void refundInsteadOfVoid() {
        UUID id = escalated(REFERENCE);

        HttpResponse<String> response = retryVoid(id, "r1", "{\"mode\":\"REFUND\"}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(response.body()).contains("\"status\":\"processing\"", "\"attention\":false");
        assertThat(column(id, "attempts")).isEqualTo("0");
        // The old key was read, never resolved: that would have ruled voiding out for good.
        assertThat(GATEWAY.requests()).contains("GET /v1/operations/by-key/" + id + ":void:21");
        assertThat(GATEWAY.tombstoned(id + ":void")).isFalse();
        sweep.sweepDue();

        assertReturned(id);
        assertThat(GATEWAY.performed()).endsWith(id + ":void-refund:21");
        assertThat(GATEWAY.refundedMinor(id)).isEqualTo(45000);
    }

    @ParameterizedTest
    @CsvSource({"VOID, REFUND, void", "REFUND, VOID, refund"})
    void aSuccessUnderTheOldModeEndsThePaymentInsteadOfSwitching(String old, String chosen, String operation) {
        UUID id = voidPending(REFERENCE);
        // The twentieth call is applied but its answer is lost.
        jdbc.update("UPDATE provider_payment SET void_mode = ?, attempts = 19 WHERE payment_id = ?", old, id);
        GATEWAY.scenario(operation, Scenario.ERROR_500_APPLIED);
        sweepAgain();
        assertThat(status(id)).isEqualTo("VOID_ESCALATED");
        assertThat(successes(id)).isEqualTo(1);
        int requests = GATEWAY.requests().size();

        HttpResponse<String> response = retryVoid(id, "r1", "{\"mode\":\"" + chosen + "\"}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(field(response, "status")).isEqualTo("failed");
        assertThat(GATEWAY.requests()).hasSize(requests + 1);
        assertThat(GATEWAY.requests().get(requests)).startsWith("GET /v1/operations/by-key/");
        assertReturned(id);
    }

    /** The old key could not be read: the gateway still lets the money go back only once. */
    @Test
    void aSwitchWithoutAnAnswerAboutTheOldKeyNeverReturnsTheMoneyTwice() {
        UUID id = voidPending(REFERENCE);
        jdbc.update("UPDATE provider_payment SET attempts = 19 WHERE payment_id = ?", id);
        GATEWAY.scenario("void", Scenario.ERROR_500_APPLIED);
        sweepAgain();
        GATEWAY.answer("operation", 500, Map.of("code", "SIM_ERROR"));

        assertThat(retryVoid(id, "r1", "{\"mode\":\"REFUND\"}").statusCode()).isEqualTo(202);
        IntStream.range(0, 20).forEach(i -> sweepAgain());
        assertThat(status(id)).isEqualTo("VOID_ESCALATED");
        assertThat(GATEWAY.refundedMinor(id)).isZero();

        assertThat(retryVoid(id, "r2", "{\"mode\":\"VOID\"}").statusCode()).isEqualTo(202);
        sweepAgain();

        assertReturned(id);
        assertThat(GATEWAY.refundedMinor(id)).isZero();
    }

    @Test
    void retryVoidIsOnlyForAnEscalatedVoid() {
        UUID id = escalated(REFERENCE);

        assertThat(retryVoid(id, null, "{\"mode\":\"VOID\"}").body()).contains("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(retryVoid(id, " ", "{\"mode\":\"VOID\"}").statusCode()).isEqualTo(400);
        for (String body : List.of("{}", "{\"mode\":\"CANCEL\"}", "{\"mode\":\"void\"}", "[]", "x",
                "{\"mode\":\"VOID\",\"mode\":\"REFUND\"}")) {
            assertThat(retryVoid(id, "k", body).body()).as(body).contains("INVALID_REQUEST");
        }
        assertThat(retryVoid(UUID.randomUUID(), "k", "{\"mode\":\"VOID\"}").statusCode()).isEqualTo(404);
        assertThat(retryVoid("nope", "k", "{\"mode\":\"VOID\"}").statusCode()).isEqualTo(404);
        assertThat(status(id)).isEqualTo("VOID_ESCALATED");

        assertThat(retryVoid(id, "k", "{\"mode\":\"VOID\"}").statusCode()).isEqualTo(202);
        // The same call again is not replayed.
        HttpResponse<String> again = retryVoid(id, "k", "{\"mode\":\"VOID\"}");
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(field(again, "code")).isEqualTo("NOT_ESCALATED");
    }

    @Test
    void twoRetriesAtOnceReopenTheVoidOnce() {
        for (int round = 0; round < 5; round++) {
            UUID id = escalated("ref-" + round);

            List<Object> answers = race(List.of(
                    () -> retryVoid(id, "a", "{\"mode\":\"VOID\"}").statusCode(),
                    () -> retryVoid(id, "b", "{\"mode\":\"REFUND\"}").statusCode()));

            assertThat(answers).containsExactlyInAnyOrder(202, 409);
            sweepAgain();
            assertReturned(id);
        }
    }

    @Test
    void leftOverAuthorizationVoided() {
        gatewayWorks();
        GATEWAY.answer("capture", 409, Map.of("code", "KEY_TOMBSTONED"));
        UUID id = UUID.fromString(field(create("k", createBody(REFERENCE, 45000)), "paymentId"));
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(column(id, "auth_void_status")).isEqualTo("PENDING");

        sweepAgain();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(column(id, "failure_code")).isEqualTo("NEVER_CAPTURED");
        assertThat(column(id, "auth_void_status")).isEqualTo("DONE");
        assertThat(GATEWAY.performed()).containsExactly(id + ":authorize:1", id + ":void:1");
        assertThat(GATEWAY.chargeStatuses(id)).containsExactly("VOIDED");
        assertThat(webhooksFor(id)).isEqualTo(1);
        makeAllDue();
        assertThat(sweep.sweepDue()).isZero();
    }

    @Test
    void aLeftOverAuthorizationThatCannotBeVoidedIsEscalatedAndThePaymentStaysFailed() {
        gatewayWorks();
        GATEWAY.scenario("capture", Scenario.DECLINE);
        GATEWAY.scenario("void", Scenario.DECLINE);
        UUID id = UUID.fromString(field(create("k", createBody(REFERENCE, 45000)), "paymentId"));
        double alerts = alerts("VOID_ESCALATED");

        IntStream.range(0, 19).forEach(i -> sweepAgain());
        assertThat(column(id, "auth_void_status")).isEqualTo("PENDING");
        sweepAgain();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(column(id, "auth_void_status")).isEqualTo("ESCALATED");
        assertThat(alerts("VOID_ESCALATED")).isEqualTo(alerts + 1);
        assertThat(sent(id + ":void:20")).hasSize(1);
        assertThat(webhooksOfType(id, "payment.attention")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM webhook_event WHERE type = 'payment.attention' "
                + "AND body LIKE '%\"attention\":true%' AND body LIKE '%\"status\":\"failed\"%'")).isEqualTo(1);
        assertThat(get("/v1/payments/" + id).body()).contains("\"attention\":true", "\"status\":\"failed\"");
        assertThat(field(retryVoid(id, "k", "{\"mode\":\"VOID\"}"), "code")).isEqualTo("NOT_ESCALATED");
    }

    /** A gateway outage long enough to escalate must not leave the hold on the card for good. */
    @Test
    void anEscalatedAuthorizationIsStillRetriedSlowlyAndReleased() {
        UUID id = escalatedHold(() -> GATEWAY.down(true));
        double alerts = alerts("VOID_ESCALATED");

        sweepAgain();

        assertThat(column(id, "auth_void_status")).isEqualTo("ESCALATED");
        // An hour, less up to a quarter of jitter.
        assertThat(count("SELECT COUNT(*) FROM provider_payment WHERE next_attempt_at "
                + "BETWEEN now() + interval '44 minutes' AND now() + interval '60 minutes'")).isEqualTo(1);
        assertThat(sweep.sweepDue()).isZero();
        GATEWAY.down(false);
        sweepAgain();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(column(id, "auth_void_status")).isEqualTo("DONE");
        assertThat(GATEWAY.chargeStatuses(id)).containsExactly("VOIDED");
        assertThat(get("/v1/payments/" + id).body()).contains("\"attention\":false", "\"status\":\"failed\"");
        // Escalated once: no second webhook or alert, whatever happened afterwards.
        assertThat(webhooksOfType(id, "payment.attention")).isEqualTo(1);
        assertThat(webhooksFor(id)).isEqualTo(2);
        assertThat(alerts("VOID_ESCALATED")).isEqualTo(alerts);
        makeAllDue();
        assertThat(sweep.sweepDue()).isZero();
    }

    @Test
    void anEscalatedAuthorizationKeepsTheKeyRules() {
        UUID id = escalatedHold(() -> GATEWAY.scenario("void", Scenario.DECLINE));
        double alerts = alerts("VOID_ESCALATED");

        sweepAgain();
        sweepAgain();
        GATEWAY.scenario("void", Scenario.ERROR_500_NOT_APPLIED);
        sweepAgain();
        GATEWAY.scenario("void", Scenario.SUCCESS);
        sweepAgain();

        assertThat(sent(id + ":void:22")).hasSize(1);
        assertThat(sent(id + ":void:23")).hasSize(2);
        assertThat(column(id, "auth_void_status")).isEqualTo("DONE");
        assertThat(webhooksOfType(id, "payment.attention")).isEqualTo(1);
        assertThat(alerts("VOID_ESCALATED")).isEqualTo(alerts);
    }

    /** A failed payment whose authorization could not be voided in twenty tries. */
    private UUID escalatedHold(Runnable fault) {
        gatewayWorks();
        GATEWAY.scenario("capture", Scenario.DECLINE);
        UUID id = UUID.fromString(field(create("k", createBody(REFERENCE, 45000)), "paymentId"));
        fault.run();
        IntStream.range(0, 20).forEach(i -> sweepAgain());
        assertThat(column(id, "auth_void_status")).isEqualTo("ESCALATED");
        return id;
    }

    /** Resolve got no answer before the authorize was known: there is no charge id yet. */
    @ParameterizedTest
    @CsvSource({"ERROR_500_APPLIED", "ERROR_500_NOT_APPLIED"})
    void anUnknownAuthorizationIsSettledBeforeAnythingIsVoided(Scenario authorize) {
        gatewayWorks();
        GATEWAY.scenario("authorize", authorize);
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        GATEWAY.down(true);
        resolve(REFERENCE, "r");
        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(column(id, "gateway_charge_id")).isNull();
        GATEWAY.down(false);

        sweepAgain();
        sweepAgain();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(column(id, "failure_code")).isEqualTo("LEDGER_UNRECOVERABLE");
        assertThat(webhooksOfType(id, "payment.failed")).isEqualTo(1);
        if (authorize == Scenario.ERROR_500_APPLIED) {
            assertThat(column(id, "auth_void_status")).isEqualTo("DONE");
            assertThat(GATEWAY.chargeStatuses(id)).containsExactly("VOIDED");
            assertThat(GATEWAY.performed("capture")).isZero();
        } else {
            assertThat(column(id, "auth_void_status")).isNull();
            assertThat(GATEWAY.performed()).isEmpty();
            assertThat(GATEWAY.tombstoned(id + ":authorize")).isTrue();
        }
    }

    @Test
    void aCaptureFoundByTheVoidIsGivenBack() {
        gatewayWorks();
        GATEWAY.scenario("capture", Scenario.ERROR_500_APPLIED);
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        driver.advance(id);
        GATEWAY.down(true);
        resolve(REFERENCE, "r");
        GATEWAY.down(false);

        sweepAgain();

        assertReturned(id);
        assertThat(GATEWAY.chargeStatuses(id)).containsExactly("VOIDED");
    }

    @Test
    void nothingIsVoidedWhileTheCaptureIsUnsettled() {
        UUID id = voidPending(REFERENCE);
        GATEWAY.down(true);

        IntStream.range(0, 20).forEach(i -> sweepAgain());

        assertThat(status(id)).isEqualTo("VOID_ESCALATED");
        assertThat(GATEWAY.requests()).noneMatch(r -> r.contains("/void"));
        GATEWAY.down(false);
        assertThat(retryVoid(id, "k", "{\"mode\":\"VOID\"}").statusCode()).isEqualTo(202);
        sweepAgain();
        assertReturned(id);
    }

    @Test
    void manyWorkersReturnTheMoneyOnce() {
        for (int round = 0; round < 10; round++) {
            UUID id = voidPending("ref-" + round);
            List<Callable<?>> workers = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                workers.add(() -> {
                    voids.advance(id);
                    return null;
                });
            }

            assertThat(race(workers)).allMatch(r -> r == null);

            assertReturned(id);
        }
    }

    /** Workers that are refused the same attempt count it once. */
    @Test
    void oneRefusedAttemptIsCountedOnce() {
        UUID id = voidPending(REFERENCE);
        GATEWAY.scenario("void", Scenario.DECLINE);
        List<Callable<?>> workers = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            workers.add(() -> {
                voids.advance(id);
                return null;
            });
        }
        for (int round = 0; round < 5; round++) {
            assertThat(race(workers)).allMatch(r -> r == null);
        }

        assertThat(Integer.parseInt(column(id, "attempts"))).isPositive()
                .isEqualTo(Integer.parseInt(column(id, "void_attempt")) - 1);
    }

    @Test
    void aWorkerThatOutlivesItsClaimChangesNothing() throws Exception {
        UUID id = voidPending(REFERENCE);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        GATEWAY.beforeAnswer(key -> {
            if (key.contains(":void:") && first.getAndSet(false)) {
                inFlight.countDown();
                await(release);
            }
        });
        CompletableFuture<Void> slow = CompletableFuture.runAsync(() -> voids.advance(id));
        assertThat(inFlight.await(5, TimeUnit.SECONDS)).isTrue();

        sweepAgain();
        assertThat(status(id)).isEqualTo("FAILED");
        release.countDown();
        slow.get(10, TimeUnit.SECONDS);

        assertReturned(id);
    }

    /** The answer of the capture arrives after the money it took has already gone back. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aLateCaptureAnswerDoesNotReopenAVoidedPayment(CapturedOutput output) throws Exception {
        gatewayWorks();
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_ref = ?", REVENUE);
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        GATEWAY.beforeAnswer(key -> {
            if (key.contains(":capture:")) {
                inFlight.countDown();
                await(release);
            }
        });
        CompletableFuture<Boolean> slow = CompletableFuture.supplyAsync(() -> driver.advance(id));
        assertThat(inFlight.await(5, TimeUnit.SECONDS)).isTrue();
        double alerts = alerts("CAPTURED_AFTER_FAILED");

        driver.resolve(id);
        sweepAgain();
        voids.advance(id);
        assertThat(status(id)).isEqualTo("FAILED");
        release.countDown();
        slow.get(10, TimeUnit.SECONDS);

        assertReturned(id);
        assertThat(alerts("CAPTURED_AFTER_FAILED")).isEqualTo(alerts);
        assertThat(output.getAll().lines()).anyMatch(line -> line.contains("WARN")
                && line.contains("capture of payment " + id) && line.contains("ignored"));
    }

    @Test
    void noRowLockIsHeldDuringAGatewayCall() {
        UUID id = escalated(REFERENCE);
        List<String> locked = new CopyOnWriteArrayList<>();
        GATEWAY.beforeApply(key -> {
            try {
                jdbc.queryForList("SELECT payment_id FROM provider_payment FOR UPDATE NOWAIT");
            } catch (RuntimeException e) {
                locked.add(key);
            }
        });
        int requests = GATEWAY.requests().size();

        retryVoid(id, "k", "{\"mode\":\"REFUND\"}");
        sweepAgain();

        assertThat(GATEWAY.requests()).hasSizeGreaterThanOrEqualTo(requests + 3);
        assertThat(locked).isEmpty();
        assertReturned(id);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
