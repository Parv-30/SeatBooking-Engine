package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.transaction.IllegalTransactionStateException;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The card step of a payment, over the API, against every scenario of the card gateway. */
class CardPaymentIT extends ProviderITBase {

    private HttpResponse<String> pay() {
        HttpResponse<String> response = create("k", createBody(REFERENCE, 45000));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return response;
    }

    private static UUID id(HttpResponse<String> response) {
        return UUID.fromString(field(response, "paymentId"));
    }

    private String webhook() {
        return jdbc.queryForObject("SELECT type || ' ' || body FROM webhook_event", String.class);
    }

    private void assertSucceededOnce(UUID id) {
        assertThat(status(id)).isEqualTo("SUCCEEDED");
        assertThat(postingsUnder(id)).isEqualTo(1);
        assertThat(webhooksFor(id)).isEqualTo(1);
        assertThat(GATEWAY.performed()).containsExactly(id + ":authorize:1", id + ":capture:1");
    }

    /** Failed with its code and webhook, and nothing in the ledger. */
    private void assertFailed(UUID id, String code, String authVoidStatus) {
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(column(id, "failure_code")).isEqualTo(code);
        assertThat(column(id, "auth_void_status")).isEqualTo(authVoidStatus);
        assertThat(postingsUnder(id)).isZero();
        assertThat(webhooksFor(id)).isEqualTo(1);
        assertThat(webhook()).startsWith("payment.failed ").contains("\"status\":\"failed\"",
                "\"failureCode\":\"" + code + "\"");
        assertThat(GATEWAY.performed("capture")).isZero();
    }

    @Test
    void success() {
        gatewayWorks();

        HttpResponse<String> response = pay();

        assertThat(field(response, "status")).isEqualTo("succeeded");
        UUID id = id(response);
        assertSucceededOnce(id);
        assertThat(field(response, "ledgerTransactionId")).isEqualTo(column(id, "ledger_transaction_id"));
        assertThat(jdbc.queryForObject("SELECT transaction_type FROM transactions WHERE idempotency_key = ?",
                String.class, "pay:" + id)).isEqualTo("CHARGE");
        // A replay answers the stored object and asks the gateway nothing.
        int requests = GATEWAY.requests().size();
        assertThat(field(create("k", createBody(REFERENCE, 45000)), "status")).isEqualTo("succeeded");
        assertThat(GATEWAY.requests()).hasSize(requests);
    }

    @ParameterizedTest
    @CsvSource({"DECLINE, DECLINED", "INSUFFICIENT_FUNDS, INSUFFICIENT_FUNDS"})
    void aDeclinedAuthorizeFailsThePayment(Scenario scenario, String code) {
        gatewayWorks();
        GATEWAY.scenario("authorize", scenario);

        HttpResponse<String> response = pay();

        assertThat(field(response, "status")).isEqualTo("failed");
        assertThat(field(response, "failureCode")).isEqualTo(code);
        assertFailed(id(response), code, null);
        assertThat(GATEWAY.requests()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"DECLINE, DECLINED", "INSUFFICIENT_FUNDS, INSUFFICIENT_FUNDS"})
    void aDeclinedCaptureFailsThePaymentAndOwesAVoid(Scenario scenario, String code) {
        gatewayWorks();
        GATEWAY.scenario("capture", scenario);

        UUID id = id(pay());

        assertFailed(id, code, "PENDING");
        assertThat(column(id, "capture_attempt")).isEqualTo("1");
    }

    @Test
    void aCaptureAfterTheDeadlineFailsThePaymentAndOwesAVoid() {
        gatewayWorks();
        GATEWAY.answer("capture", 409, Map.of("code", "CAPTURE_DEADLINE_PASSED"));

        assertFailed(id(pay()), "CAPTURE_DEADLINE_PASSED", "PENDING");
    }

    /** The operation happened but its answer was lost: the same key finds it again. */
    @ParameterizedTest
    @CsvSource({"authorize, TIMEOUT_APPLIED", "authorize, ERROR_500_APPLIED", "authorize, UNKNOWN_THEN_SUCCESS",
            "capture, TIMEOUT_APPLIED", "capture, ERROR_500_APPLIED", "capture, UNKNOWN_THEN_SUCCESS"})
    void aLostAnswerIsRecoveredByTheSweep(String operation, Scenario scenario) {
        gatewayWorks();
        GATEWAY.scenario(operation, scenario);

        HttpResponse<String> response = pay();
        UUID id = id(response);

        assertThat(field(response, "status")).isEqualTo("processing");
        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(webhooksFor(id)).isZero();
        makeAllDue();
        sweep.sweepDue();

        assertSucceededOnce(id);
    }

    /** Nothing happened: the same key is sent again, with a growing wait, and never fails by itself. */
    @ParameterizedTest
    @CsvSource({"authorize, TIMEOUT_NOT_APPLIED", "authorize, ERROR_500_NOT_APPLIED",
            "capture, TIMEOUT_NOT_APPLIED", "capture, ERROR_500_NOT_APPLIED"})
    void anUnappliedCallIsSentAgainUnderTheSameKey(String operation, Scenario scenario) {
        gatewayWorks();
        GATEWAY.scenario(operation, scenario);
        UUID id = id(pay());

        for (int attempt = 2; attempt <= 3; attempt++) {
            makeAllDue();
            sweep.sweepDue();
            assertThat(status(id)).isEqualTo("PROCESSING");
            assertThat(column(id, "attempts")).isEqualTo(Integer.toString(attempt));
        }
        assertThat(count("SELECT COUNT(*) FROM provider_payment WHERE next_attempt_at > now()")).isEqualTo(1);
        int requests = GATEWAY.requests().size();
        sweep.sweepDue();
        assertThat(GATEWAY.requests()).as("not due yet").hasSize(requests);
        assertThat(GATEWAY.requests()).allMatch(r -> !r.contains(":") || r.endsWith(":1"));

        gatewayWorks();
        makeAllDue();
        sweep.sweepDue();
        assertSucceededOnce(id);
    }

    @Test
    void resolveOfAnUnappliedCaptureTombstonesItAndFails() {
        gatewayWorks();
        GATEWAY.scenario("capture", Scenario.TIMEOUT_NOT_APPLIED);
        UUID id = id(pay());

        HttpResponse<String> resolved = resolve(REFERENCE, "r");

        assertThat(field(resolved, "status")).isEqualTo("failed");
        assertFailed(id, "NEVER_CAPTURED", "PENDING");
        assertThat(GATEWAY.tombstoned(id + ":capture")).isTrue();
        gatewayWorks();
        makeAllDue();
        sweep.sweepDue();
        assertThat(GATEWAY.performed("capture")).isZero();
        // A second resolve reports.
        assertThat(field(resolve(REFERENCE, "r"), "status")).isEqualTo("failed");
        assertThat(webhooksFor(id)).isEqualTo(1);
    }

    @Test
    void resolveOfAnUnappliedAuthorizeKillsIt() {
        UUID id = id(pay());

        assertThat(field(resolve(REFERENCE, "r"), "status")).isEqualTo("failed");

        assertFailed(id, "NEVER_CAPTURED", null);
        assertThat(GATEWAY.tombstoned(id + ":authorize")).isTrue();
        assertThat(GATEWAY.chargeStatuses(id)).isEmpty();
    }

    /** The authorize outcome was unknown: resolve finds the charge, so that it can be voided. */
    @Test
    void resolveOfAnUnknownAuthorizationKeepsTheChargeToVoid() {
        gatewayWorks();
        GATEWAY.scenario("authorize", Scenario.ERROR_500_APPLIED);
        UUID id = id(pay());
        assertThat(column(id, "gateway_charge_id")).isNull();

        resolve(REFERENCE, "r");

        assertFailed(id, "NEVER_CAPTURED", "PENDING");
        assertThat(column(id, "gateway_charge_id")).isNotNull();
        assertThat(GATEWAY.requests()).noneMatch(r -> r.startsWith("GET "));
    }

    @Test
    void resolveOfADeclinedButUnrecordedAuthorizeFailsWithTheDeclineCode() {
        gatewayWorks();
        GATEWAY.scenario("authorize", Scenario.DECLINE);
        UUID id = newPayment(REFERENCE);
        // The decline was recorded by the gateway, but its answer never got here.
        GATEWAY.beforeAnswer(key -> {
            GATEWAY.beforeAnswer(k -> {
            });
            throw new IllegalStateException("connection lost");
        });
        driver.advance(id);
        assertThat(status(id)).isEqualTo("PROCESSING");

        resolve(REFERENCE, "r");

        assertFailed(id, "DECLINED", null);
    }

    @Test
    void resolveOfAnAppliedCaptureKeepsTheMoneyAndTheSweepPostsIt() {
        gatewayWorks();
        GATEWAY.scenario("capture", Scenario.ERROR_500_APPLIED);
        UUID id = id(pay());

        HttpResponse<String> resolved = resolve(REFERENCE, "r");

        assertThat(field(resolved, "status")).isEqualTo("processing");
        assertThat(status(id)).isEqualTo("CAPTURED");
        sweep.sweepDue();
        assertSucceededOnce(id);
    }

    @ParameterizedTest
    @EnumSource(value = Scenario.class, names = {"SUCCESS", "ERROR_500_NOT_APPLIED"})
    void resolveWithNoAnswerGoesToVoidPending(Scenario authorize) {
        gatewayWorks();
        GATEWAY.scenario("authorize", authorize);
        GATEWAY.scenario("capture", Scenario.ERROR_500_NOT_APPLIED);
        UUID id = id(pay());
        GATEWAY.down(true);

        HttpResponse<String> resolved = resolve(REFERENCE, "r");

        assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);
        assertThat(field(resolved, "status")).isEqualTo("processing");
        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(webhooksFor(id)).isZero();
        // The card step is over: only the void may follow.
        gatewayWorks();
        GATEWAY.down(false);
        int requests = GATEWAY.requests().size();
        makeAllDue();
        sweep.sweepDue();
        driver.advance(id);
        assertThat(GATEWAY.requests().subList(requests, GATEWAY.requests().size()))
                .noneMatch(r -> r.startsWith("POST /v1/charges ") || r.contains("/capture "));
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(GATEWAY.performed("capture")).isZero();
    }

    @ParameterizedTest
    @CsvSource({"409, IDEMPOTENCY_CONFLICT", "422, KEY_MISMATCH", "422, INVALID_REQUEST", "404, NOT_FOUND"})
    void aCallerErrorLeavesThePaymentUnknownAndAlerts(int httpStatus, String code) {
        gatewayWorks();
        GATEWAY.answer("capture", httpStatus, Map.of("code", code));
        double alerts = alerts("GATEWAY_REQUEST_REJECTED");

        UUID id = id(pay());

        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(column(id, "capture_attempt")).isEqualTo("1");
        assertThat(alerts("GATEWAY_REQUEST_REJECTED")).isEqualTo(alerts + 1);
        assertThat(webhooksFor(id)).isZero();
    }

    @ParameterizedTest
    @CsvSource({"authorize", "capture"})
    void aTombstonedKeyIsTerminalAndTheAttemptNumberStays(String operation) {
        gatewayWorks();
        GATEWAY.answer(operation, 409, Map.of("code", "KEY_TOMBSTONED"));

        UUID id = id(pay());

        assertFailed(id, "NEVER_CAPTURED", operation.equals("capture") ? "PENDING" : null);
        assertThat(column(id, operation + "_attempt")).isEqualTo("1");
    }

    @Test
    void aRefusedTokenFailsThePayment() {
        gatewayWorks();
        GATEWAY.answer("authorize", 422, Map.of("code", "INVALID_TOKEN"));

        assertFailed(id(pay()), "INVALID_TOKEN", null);
    }

    /** A refusal speaks for its own attempt only: a later one may have succeeded. */
    @ParameterizedTest
    @CsvSource({"advance", "resolve"})
    void aRefusalOfAnEarlierAttemptDoesNotFailThePayment(String path) {
        gatewayWorks();
        GATEWAY.scenario("capture", Scenario.DECLINE);
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        GATEWAY.beforeAnswer(key -> raiseCaptureAttempt(id));
        if (path.equals("resolve")) {
            // The decline is on record at the gateway before resolve asks about it.
            GATEWAY.beforeAnswer(key -> {
                throw new IllegalStateException("connection lost");
            });
            driver.advance(id);
            GATEWAY.beforeApply(key -> raiseCaptureAttempt(id));
            driver.resolve(id);
        } else {
            driver.advance(id);
        }

        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(webhooksFor(id)).isZero();
    }

    private void raiseCaptureAttempt(UUID id) {
        jdbc.update("UPDATE provider_payment SET capture_attempt = 2 WHERE payment_id = ?", id);
    }

    @Test
    void aCaptureFoundAfterThePaymentFailedIsGivenBack() {
        gatewayWorks();
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        GATEWAY.beforeAnswer(key -> jdbc.update("UPDATE provider_payment SET status = 'FAILED', "
                + "failure_code = 'X', auth_void_status = 'PENDING' WHERE payment_id = ?", id));
        double alerts = alerts("CAPTURED_AFTER_FAILED");

        driver.advance(id);

        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(column(id, "failure_code")).isNull();
        assertThat(column(id, "auth_void_status")).isNull();
        assertThat(alerts("CAPTURED_AFTER_FAILED")).isEqualTo(alerts + 1);
        assertThat(postingsUnder(id)).isZero();
    }

    /** A gateway call may take seconds: nobody may be waiting on the payment's row meanwhile. */
    @Test
    void noRowLockIsHeldDuringAGatewayCall() {
        gatewayWorks();
        GATEWAY.scenario("capture", Scenario.ERROR_500_NOT_APPLIED);
        List<String> locked = new CopyOnWriteArrayList<>();
        GATEWAY.beforeApply(key -> {
            try {
                jdbc.queryForList("SELECT payment_id FROM provider_payment FOR UPDATE NOWAIT");
                jdbc.queryForList("SELECT account_ref FROM accounts FOR UPDATE NOWAIT");
            } catch (RuntimeException e) {
                locked.add(key);
            }
        });

        pay();
        resolve(REFERENCE, "r");

        assertThat(GATEWAY.requests()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(locked).isEmpty();
    }

    /** A hold placed after the deadline could never be captured: the key is settled instead. */
    @ParameterizedTest
    @CsvSource({"ERROR_500_NOT_APPLIED, NEVER_CAPTURED", "DECLINE, DECLINED"})
    void noNewAuthorizationIsPlacedAfterTheCaptureDeadline(Scenario first, String failureCode) {
        gatewayWorks();
        GATEWAY.scenario("authorize", first);
        UUID id = newPayment(REFERENCE);
        if (first == Scenario.DECLINE) {
            // Recorded by the gateway, but the answer is lost.
            GATEWAY.beforeAnswer(key -> {
                throw new IllegalStateException("connection lost");
            });
        }
        driver.advance(id);
        GATEWAY.scenario("authorize", Scenario.SUCCESS);
        deadlinePassed(id);

        makeAllDue();
        sweep.sweepDue();

        assertThat(GATEWAY.requests()).filteredOn(r -> r.startsWith("POST /v1/charges ")).hasSize(1);
        assertThat(GATEWAY.performed()).isEmpty();
        assertFailed(id, failureCode, null);
    }

    @Test
    void anAuthorizationFoundAfterTheCaptureDeadlineIsStillReleased() {
        gatewayWorks();
        GATEWAY.scenario("authorize", Scenario.ERROR_500_APPLIED);
        GATEWAY.answer("capture", 409, Map.of("code", "CAPTURE_DEADLINE_PASSED"));
        UUID id = newPayment(REFERENCE);
        driver.advance(id);
        deadlinePassed(id);

        makeAllDue();
        sweep.sweepDue();
        assertFailed(id, "CAPTURE_DEADLINE_PASSED", "PENDING");
        makeAllDue();
        sweep.sweepDue();

        assertThat(GATEWAY.requests()).filteredOn(r -> r.startsWith("POST /v1/charges ")).hasSize(1);
        assertThat(GATEWAY.chargeStatuses(id)).containsExactly("VOIDED");
        assertThat(column(id, "auth_void_status")).isEqualTo("DONE");
    }

    /** Never failed without asking: the authorization may exist. */
    @Test
    void anUnansweredAuthorizationStaysProcessingAfterTheCaptureDeadline() {
        UUID id = newPayment(REFERENCE);
        deadlinePassed(id);
        GATEWAY.down(true);

        driver.advance(id);

        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(GATEWAY.requests()).containsExactly("POST /v1/operations/by-key/" + id + ":authorize:1/resolve");
    }

    private void deadlinePassed(UUID id) {
        jdbc.update("UPDATE provider_payment SET capture_by = now() - interval '1 second' WHERE payment_id = ?", id);
    }

    /** Postgres quotes the whole failing row in the detail of an error, and errors are logged. */
    @Test
    void aDatabaseErrorDoesNotQuoteTheCardToken() {
        UUID id = newPayment(REFERENCE);

        assertThatThrownBy(() -> setStatus(id, "BOGUS")).satisfies(error -> {
            StringWriter logged = new StringWriter();
            error.printStackTrace(new PrintWriter(logged));
            assertThat(logged.toString()).contains("provider_payment_status_check").doesNotContain(TOKEN);
        });
    }

    @Test
    void aStatusIsOnlyWrittenInATransaction() {
        UUID id = newPayment(REFERENCE);

        assertThatThrownBy(() -> store.move(id, ProviderPaymentMachine.Status.PROCESSING,
                ProviderPaymentMachine.Status.CAPTURED, null, null))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(status(id)).isEqualTo("PROCESSING");
    }
}
