package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/** Provider refunds (RFC 0002 section 5.6): the card step, the posting, escalation and retry. */
class ProviderRefundIT extends ProviderITBase {

    private static final String REFUND = "refund:" + REFERENCE;

    private UUID payment;

    private void aPayment() {
        payment = succeededPayment(REFERENCE);
    }

    /** One card refund, one posting and the cap moved from reserved to refunded. */
    private void assertRefundedOnce(UUID refund, long amount) {
        assertThat(refundColumn(refund, "status")).isEqualTo("SUCCEEDED");
        assertThat(GATEWAY.performed("refund")).isEqualTo(1);
        assertThat(GATEWAY.refundedMinor(payment)).isEqualTo(amount);
        assertThat(refundPostings(payment)).isEqualTo(1);
        assertThat(cap(payment)).isEqualTo("0/" + amount);
        assertThat(chargeRefundedMinor(payment)).isEqualTo(amount);
        assertThat(webhooksOfType(refund, "refund.succeeded")).isEqualTo(1);
    }

    @Test
    void aReplayReturnsTheCurrentObject() {
        aPayment();
        GATEWAY.scenario("refund", Scenario.ERROR_500_NOT_APPLIED);
        UUID refund = newRefund(payment, REFUND, 33750);

        HttpResponse<String> processing = refund(payment, REFUND, refundBody(REFUND, 33750));
        GATEWAY.scenario("refund", Scenario.SUCCESS);
        sweepAgain();
        HttpResponse<String> succeeded = refund(payment, REFUND, refundBody(REFUND, 33750));

        assertThat(List.of(processing, succeeded)).allSatisfy(r -> {
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.headers().firstValue("X-Idempotent-Replay")).contains("true");
            assertThat(field(r, "refundId")).isEqualTo(refund.toString());
        });
        assertThat(field(processing, "status")).isEqualTo("processing");
        assertThat(processing.body()).doesNotContain("ledgerTransactionId", "failureCode");
        assertThat(field(succeeded, "status")).isEqualTo("succeeded");
        assertRefundedOnce(refund, 33750);
        assertThat(get("/v1/refunds/" + refund).body()).isEqualTo(succeeded.body());
        assertThat(get("/v1/refunds/by-reference/" + REFUND).body()).isEqualTo(succeeded.body());
    }

    @Test
    void oneKeyWithAnotherAmountOrPaymentAndOneReferenceWithAnotherKeyAreRefused() {
        UUID other = succeededPayment("b-other");
        aPayment();
        newRefund(payment, REFUND, 100);

        assertThat(refund(payment, REFUND, refundBody(REFUND, 101)).body()).contains("IDEMPOTENCY_CONFLICT");
        assertThat(refund(other, REFUND, refundBody(REFUND, 100)).body()).contains("IDEMPOTENCY_CONFLICT");
        HttpResponse<String> reused = refund(payment, "another-key", refundBody(REFUND, 100));
        assertThat(reused.statusCode()).isEqualTo(409);
        assertThat(reused.body()).contains("REFERENCE_ALREADY_USED");
        assertThat(cap(payment)).isEqualTo("0/100");
        assertThat(cap(other)).isEqualTo("0/0");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "[]", "{\"amountMinor\":1}", "{\"reference\":\"r\"}",
            "{\"reference\":\"r\",\"amountMinor\":0}", "{\"reference\":\"r\",\"amountMinor\":-1}",
            "{\"reference\":\"r\",\"amountMinor\":1.5}", "{\"reference\":\"r\",\"amountMinor\":1.0}",
            "{\"reference\":\"r\",\"amountMinor\":1e3}", "{\"reference\":\"r\",\"amountMinor\":\"1\"}",
            "{\"reference\":\"r\",\"amountMinor\":10000000001}",
            "{\"reference\":\"r\",\"amountMinor\":99999999999999999999}",
            "{\"reference\":\"a/b\",\"amountMinor\":1}",
            "{\"reference\":\"r\",\"amountMinor\":1,\"amountMinor\":2}",
            "{\"reference\":\"r\",\"amountMinor\":1,\"metadata\":{\"a\":\"1\",\"a\":\"2\"}}",
            "{\"reference\":\"r\",\"amountMinor\":1,\"metadata\":{\"a\":1}}",
            "{\"reference\":\"r\",\"amountMinor\":1,\"metadata\":\"x\"}",
            "{\"reference\":\"r\",\"amountMinor\":1,\"metadata\":{\"a\":\"\\u0000\"}}",
            "{\"reference\":\"r\",\"amountMinor\":1} {}"})
    void aMalformedRequestIsRefusedAndReservesNothing(String body) {
        aPayment();

        HttpResponse<String> response = refund(payment, "k", body);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(response.body()).contains("\"code\":\"INVALID_REQUEST\"");
        assertThat(cap(payment)).isEqualTo("0/0");
        assertThat(count("SELECT COUNT(*) FROM provider_refund")).isZero();
    }

    @Test
    void metadataIsBoundedAtFourKilobytes() {
        aPayment();
        String over = "{\"reference\":\"r\",\"amountMinor\":1,\"metadata\":{\"a\":\"" + "x".repeat(4096) + "\"}}";

        assertThat(refund(payment, "k", over).statusCode()).isEqualTo(400);
        assertThat(cap(payment)).isEqualTo("0/0");
    }

    @Test
    void keysAndUnknownObjectsAreAnsweredAsForPayments() {
        aPayment();
        UUID refund = newRefund(payment, REFUND, 100);

        for (HttpResponse<String> missing : List.of(refund(payment, null, refundBody("r", 1)),
                refund(payment, " ", refundBody("r", 1)), retryRefund(refund, null), retryRefund(refund, " "))) {
            assertThat(missing.statusCode()).isEqualTo(400);
            assertThat(missing.body()).contains("IDEMPOTENCY_KEY_REQUIRED");
        }
        for (HttpResponse<String> unknown : List.of(refund(UUID.randomUUID(), "k", refundBody("r", 1)),
                refund("nope", "k2", refundBody("r", 1)), get("/v1/refunds/" + UUID.randomUUID()),
                get("/v1/refunds/nope"), get("/v1/refunds/by-reference/nope"),
                retryRefund(UUID.randomUUID(), "k"), retryRefund("nope", "k"))) {
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(404);
            assertThat(unknown.body()).contains("\"code\":\"NOT_FOUND\"");
        }
        // Another merchant's objects do not exist.
        jdbc.update("INSERT INTO merchant (merchant_id, webhook_url) VALUES ('other', 'http://x') "
                + "ON CONFLICT DO NOTHING");
        jdbc.update("UPDATE provider_refund SET merchant_id = 'other'");
        jdbc.update("UPDATE provider_payment SET merchant_id = 'other'");
        assertThat(get("/v1/refunds/" + refund).statusCode()).isEqualTo(404);
        assertThat(get("/v1/refunds/by-reference/" + REFUND).statusCode()).isEqualTo(404);
        assertThat(retryRefund(refund, "k").statusCode()).isEqualTo(404);
        assertThat(refund(payment, "k3", refundBody("r", 1)).statusCode()).isEqualTo(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROCESSING", "CAPTURED", "FAILED", "VOID_PENDING", "VOID_ESCALATED"})
    void onlyASucceededPaymentCanBeRefunded(String status) {
        aPayment();
        setStatus(payment, status);

        HttpResponse<String> response = refund(payment, "k", refundBody("r", 1));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("\"code\":\"PAYMENT_NOT_SUCCEEDED\"");
        assertThat(cap(payment)).isEqualTo("0/0");
    }

    @Test
    void crashBeforePostingEndsWithOneCardRefundAndOnePosting() {
        aPayment();
        doThrow(new IllegalStateException("crash")).when(crashHooks).at(eq("before-refund-posting"), any());
        UUID refund = newRefund(payment, REFUND, 9000);
        assertThat(refundColumn(refund, "status")).isEqualTo("PROCESSING");
        assertThat(cap(payment)).isEqualTo("9000/0");
        reset(crashHooks);

        sweepAgain();

        assertRefundedOnce(refund, 9000);
        assertThat(sent(refund + ":refund:1")).hasSize(1);
    }

    @Test
    void crashAfterTheCardRefundSendsTheSameKeyAgain() {
        aPayment();
        doThrow(new IllegalStateException("crash")).when(crashHooks).at(eq("after-card-refund"), any());
        UUID refund = newRefund(payment, REFUND, 9000);
        assertThat(refundColumn(refund, "card_refunded")).isEqualTo("false");
        reset(crashHooks);

        sweepAgain();

        assertRefundedOnce(refund, 9000);
        assertThat(sent(refund + ":refund:1")).hasSize(2);
    }

    @Test
    void aCrashBeforeAnyCardCallIsFinishedByTheSweep() {
        aPayment();
        doThrow(new IllegalStateException("crash")).when(crashHooks).at(eq("refund-created"), any());
        UUID refund = newRefund(payment, REFUND, 9000);
        assertThat(GATEWAY.performed("refund")).isZero();
        reset(crashHooks);

        sweepAgain();

        assertRefundedOnce(refund, 9000);
    }

    @ParameterizedTest
    @EnumSource(value = Scenario.class, names = {"SUCCESS", "TIMEOUT_APPLIED", "TIMEOUT_NOT_APPLIED",
            "ERROR_500_APPLIED", "ERROR_500_NOT_APPLIED", "UNKNOWN_THEN_SUCCESS"})
    void everyUnansweredCardRefundEndsRefundedExactlyOnce(Scenario scenario) {
        aPayment();
        GATEWAY.scenario("refund", scenario);
        UUID refund = newRefund(payment, REFUND, 9000);
        if (scenario != Scenario.SUCCESS) {
            assertThat(refundColumn(refund, "status")).isEqualTo("PROCESSING");
            assertThat(cap(payment)).isEqualTo("9000/0");
        }
        GATEWAY.scenario("refund", Scenario.SUCCESS);

        sweepAgain();

        assertRefundedOnce(refund, 9000);
        assertThat(sent(refund + ":refund:2")).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = Scenario.class, names = {"DECLINE", "INSUFFICIENT_FUNDS"})
    void aRefusedCardRefundFailsReleasesTheCapAndARetryUsesANewKey(Scenario scenario) {
        aPayment();
        GATEWAY.scenario("refund", scenario);

        HttpResponse<String> created = refund(payment, REFUND, refundBody(REFUND, 33750));

        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(field(created, "status")).isEqualTo("failed");
        assertThat(field(created, "failureCode")).isEqualTo(scenario == Scenario.DECLINE
                ? "DECLINED" : "INSUFFICIENT_FUNDS");
        UUID refund = UUID.fromString(field(created, "refundId"));
        assertThat(cap(payment)).isEqualTo("0/0");
        assertThat(refundPostings(payment)).isZero();
        assertThat(webhooksOfType(refund, "refund.failed")).isEqualTo(1);
        sweepAgain();
        assertThat(sent(refund + ":refund:1")).hasSize(1);

        GATEWAY.scenario("refund", Scenario.SUCCESS);
        HttpResponse<String> retried = retryRefund(refund, "retry");
        assertThat(retried.statusCode()).isEqualTo(202);
        assertThat(field(retried, "status")).isEqualTo("processing");
        assertThat(retried.body()).doesNotContain("failureCode");
        assertThat(cap(payment)).isEqualTo("33750/0");
        sweepAgain();

        assertRefundedOnce(refund, 33750);
        assertThat(sent(refund + ":refund:2")).hasSize(1);
        assertThat(GATEWAY.performed()).filteredOn(k -> k.contains(":refund:")).containsExactly(refund + ":refund:2");
    }

    @Test
    void anUnknownAnswerAfterARetryKeepsTheNewKey() {
        aPayment();
        GATEWAY.scenario("refund", Scenario.DECLINE);
        UUID refund = newRefund(payment, REFUND, 9000);
        GATEWAY.scenario("refund", Scenario.ERROR_500_APPLIED);
        retryRefund(refund, "retry");
        sweepAgain();
        GATEWAY.scenario("refund", Scenario.SUCCESS);

        sweepAgain();

        assertRefundedOnce(refund, 9000);
        assertThat(sent(refund + ":refund:2")).hasSize(2);
        assertThat(sent(refund + ":refund:3")).isEmpty();
    }

    @Test
    void aTombstonedKeyIsTerminalAndTheAttemptNumberStays() {
        aPayment();
        GATEWAY.answer("refund", 409, Map.of("code", "KEY_TOMBSTONED"));
        UUID refund = newRefund(payment, REFUND, 9000);
        assertThat(refundColumn(refund, "status")).isEqualTo("FAILED");
        assertThat(cap(payment)).isEqualTo("0/0");

        retryRefund(refund, "retry");
        sweepAgain();

        assertThat(refundColumn(refund, "status")).isEqualTo("FAILED");
        assertThat(refundColumn(refund, "card_attempt")).isEqualTo("1");
        assertThat(sent(refund + ":refund:1")).hasSize(2);
        assertThat(sent(refund + ":refund:2")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"IDEMPOTENCY_CONFLICT", "KEY_MISMATCH"})
    void aRejectedRequestIsUnknownAndAlerted(String code) {
        aPayment();
        GATEWAY.answer("refund", code.equals("KEY_MISMATCH") ? 422 : 409, Map.of("code", code));
        double before = alerts("GATEWAY_REQUEST_REJECTED");

        UUID refund = newRefund(payment, REFUND, 9000);

        assertThat(refundColumn(refund, "status")).isEqualTo("PROCESSING");
        assertThat(cap(payment)).isEqualTo("9000/0");
        assertThat(alerts("GATEWAY_REQUEST_REJECTED")).isEqualTo(before + 1);
    }

    @Test
    void twentyUnansweredCallsEscalateAndKeepTheCapAndARetryUsesTheSameKey() {
        aPayment();
        GATEWAY.scenario("refund", Scenario.ERROR_500_NOT_APPLIED);
        UUID refund = newRefund(payment, REFUND, 45000);
        double before = alerts("REFUND_ESCALATED");
        for (int i = 0; i < 25; i++) {
            sweepAgain();
        }

        assertThat(refundColumn(refund, "status")).isEqualTo("ESCALATED");
        assertThat(sent(refund + ":refund:1")).hasSize(20);
        assertThat(cap(payment)).isEqualTo("45000/0");
        assertThat(webhooksOfType(refund, "refund.attention")).isEqualTo(1);
        assertThat(alerts("REFUND_ESCALATED")).isEqualTo(before + 1);
        HttpResponse<String> view = get("/v1/refunds/" + refund);
        assertThat(view.body()).contains("\"status\":\"processing\"", "\"attention\":true");
        assertThat(refund(payment, "k", refundBody("r2", 1)).body()).contains("\"remainingMinor\":0");

        GATEWAY.scenario("refund", Scenario.SUCCESS);
        HttpResponse<String> retried = retryRefund(refund, "retry");
        assertThat(retried.body()).contains("\"status\":\"processing\"", "\"attention\":false");
        sweepAgain();

        assertRefundedOnce(refund, 45000);
        assertThat(sent(refund + ":refund:2")).isEmpty();
    }

    @Test
    void aFrozenRevenueAccountEscalatesAndARetryPostsWithoutASecondCardCall() {
        aPayment();
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_ref = ?", REVENUE);
        UUID refund = newRefund(payment, REFUND, 9000);

        assertThat(refundColumn(refund, "status")).isEqualTo("ESCALATED");
        assertThat(refundColumn(refund, "card_refunded")).isEqualTo("true");
        assertThat(cap(payment)).isEqualTo("9000/0");
        assertThat(webhooksOfType(refund, "refund.attention")).isEqualTo(1);
        assertThat(refundPostings(payment)).isZero();

        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE account_ref = ?", REVENUE);
        assertThat(retryRefund(refund, "retry").statusCode()).isEqualTo(202);
        sweepAgain();

        assertRefundedOnce(refund, 9000);
        assertThat(sent(refund + ":refund:1")).hasSize(1);
    }

    @Test
    void retryOfARunningOrFinishedRefundChangesNothing() {
        aPayment();
        GATEWAY.scenario("refund", Scenario.ERROR_500_NOT_APPLIED);
        UUID refund = newRefund(payment, REFUND, 9000);
        String running = refundColumn(refund, "attempts") + " " + refundColumn(refund, "next_attempt_at");

        HttpResponse<String> processing = retryRefund(refund, "a");

        assertThat(processing.statusCode()).isEqualTo(202);
        assertThat(field(processing, "status")).isEqualTo("processing");
        assertThat(refundColumn(refund, "attempts") + " " + refundColumn(refund, "next_attempt_at"))
                .isEqualTo(running);
        GATEWAY.scenario("refund", Scenario.SUCCESS);
        sweepAgain();
        HttpResponse<String> succeeded = retryRefund(refund, "b");
        assertThat(succeeded.statusCode()).isEqualTo(202);
        assertThat(field(succeeded, "status")).isEqualTo("succeeded");
        assertRefundedOnce(refund, 9000);
    }

    /** The first worker's refusal arrives after the refund was reopened under a new key. */
    @Test
    void aRefusalOfAnEarlierAttemptDoesNotFailTheReopenedRefund() {
        aPayment();
        GATEWAY.scenario("refund", Scenario.DECLINE);
        AtomicBoolean once = new AtomicBoolean();
        GATEWAY.beforeAnswer(key -> {
            if (key.endsWith(":refund:1") && once.compareAndSet(false, true)) {
                // Meanwhile another worker records the same refusal and the merchant retries.
                sweepAgain();
                retryRefund(UUID.fromString(key.substring(0, key.indexOf(':'))), "retry");
            }
        });

        UUID refund = newRefund(payment, REFUND, 9000);

        assertThat(refundColumn(refund, "status")).isEqualTo("PROCESSING");
        assertThat(cap(payment)).isEqualTo("9000/0");
        assertThat(webhooksOfType(refund, "refund.failed")).isEqualTo(1);
        GATEWAY.scenario("refund", Scenario.SUCCESS);
        sweepAgain();
        assertRefundedOnce(refund, 9000);
    }

    /** An escalated refund still learns of a card refund that answers late. */
    @Test
    void aLateSuccessOfAnEscalatedRefundIsRecordedAndNotSentAgain() {
        aPayment();
        AtomicBoolean once = new AtomicBoolean();
        GATEWAY.beforeAnswer(key -> {
            if (key.endsWith(":refund:1") && once.compareAndSet(false, true)) {
                jdbc.update("UPDATE provider_refund SET status = 'ESCALATED'");
            }
        });

        UUID refund = newRefund(payment, REFUND, 9000);

        assertThat(refundColumn(refund, "status")).isEqualTo("ESCALATED");
        assertThat(refundColumn(refund, "card_refunded")).isEqualTo("true");
        retryRefund(refund, "retry");
        sweepAgain();
        assertRefundedOnce(refund, 9000);
        assertThat(sent(refund + ":refund:1")).hasSize(1);
    }

    /** The gateway should never allow this; if it does, the fact is kept and a person is told. */
    @Test
    void aSuccessThatArrivesForAFailedRefundIsRecordedAlertedAndNotSentAgain() {
        aPayment();
        AtomicBoolean once = new AtomicBoolean();
        GATEWAY.beforeAnswer(key -> {
            if (key.endsWith(":refund:1") && once.compareAndSet(false, true)) {
                jdbc.update("UPDATE provider_refund SET status = 'FAILED', failure_code = 'DECLINED'");
                jdbc.update("UPDATE provider_payment SET refund_reserved_minor = 0");
            }
        });
        double before = alerts("CARD_REFUNDED_AFTER_FAILED");

        UUID refund = newRefund(payment, REFUND, 9000);

        assertThat(refundColumn(refund, "card_refunded")).isEqualTo("true");
        assertThat(alerts("CARD_REFUNDED_AFTER_FAILED")).isEqualTo(before + 1);
        retryRefund(refund, "retry");
        sweepAgain();
        assertRefundedOnce(refund, 9000);
        assertThat(sent(refund + ":refund:1")).hasSize(1);
    }

    @Test
    void noRowIsLockedDuringTheCardRefund() {
        aPayment();
        List<String> locked = new ArrayList<>();
        GATEWAY.beforeApply(key -> {
            try {
                jdbc.queryForList("SELECT refund_id FROM provider_refund FOR UPDATE NOWAIT");
                jdbc.queryForList("SELECT payment_id FROM provider_payment FOR UPDATE NOWAIT");
                jdbc.queryForList("SELECT account_ref FROM accounts FOR UPDATE NOWAIT");
            } catch (RuntimeException e) {
                locked.add(e.getMessage());
            }
        });

        UUID refund = newRefund(payment, REFUND, 9000);

        assertThat(locked).isEmpty();
        assertRefundedOnce(refund, 9000);
    }
}
