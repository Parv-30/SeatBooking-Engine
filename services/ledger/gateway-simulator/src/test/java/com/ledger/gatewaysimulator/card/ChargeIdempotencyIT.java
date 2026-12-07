package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ChargeIdempotencyIT extends ChargeApiSupport {

    @Test
    void authorizeTwiceWithOneKeyMakesOneChargeAndEqualBodies() {
        String p = object("p");
        String token = token();

        HttpResponse<String> first = authorize(p + ":authorize:1", token, 45000);
        HttpResponse<String> second = authorize(p + ":authorize:1", token, 45000);

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(json(first).path("status").asString()).isEqualTo("AUTHORIZED");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(charges(p)).isEqualTo(1);
    }

    @Test
    void aReplayAfterTheTokenIsConsumedAndExpiredReturnsTheFirstBody() {
        String p = object("p");
        String token = token();
        HttpResponse<String> first = authorize(p + ":authorize:1", token, 45000);
        jdbc.update("UPDATE sim_card_token SET expires_at = now() - interval '1 hour' WHERE token = ?", token);

        HttpResponse<String> replay = authorize(p + ":authorize:1", token, 45000);

        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.body()).isEqualTo(first.body());
    }

    @Test
    void concurrentAuthorizesWithOneKeyMakeOneCharge() throws Exception {
        String p = object("p");
        String token = token();

        List<HttpResponse<String>> responses =
                together(repeat(20, () -> authorize(p + ":authorize:1", token, 45000)));

        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(200));
        assertThat(responses.stream().map(HttpResponse::body).distinct()).hasSize(1);
        assertThat(charges(p)).isEqualTo(1);
    }

    @Test
    void twentyConcurrentCapturesWithOneKeyMakeOneTransition() throws Exception {
        String p = object("p");
        String chargeId = authorized(p, 45000);

        List<HttpResponse<String>> responses = together(repeat(20, () -> capture(chargeId, p + ":capture:1")));

        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(200));
        assertThat(responses.stream().map(HttpResponse::body).distinct()).hasSize(1);
        assertThat(json(responses.get(0)).path("status").asString()).isEqualTo("CAPTURED");
        assertThat(status(chargeId)).isEqualTo("CAPTURED");
        assertThat(operations(p + ":capture")).isEqualTo(1);
    }

    @Test
    void aCaptureReplayAfterTheDeadlineStillSucceeds() {
        String p = object("p");
        String chargeId = authorized(p, 45000);
        HttpResponse<String> first = capture(chargeId, p + ":capture:1");
        jdbc.update("UPDATE sim_charge SET capture_by = now() - interval '1 hour' WHERE charge_id = ?::uuid", chargeId);

        HttpResponse<String> replay = capture(chargeId, p + ":capture:1");

        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.body()).isEqualTo(first.body());
    }

    @Test
    void refundsNeverExceedTheChargeAndAReplayAddsNothing() {
        String chargeId = captured(object("p"), 45000);
        String r1 = object("r");
        String r2 = object("r");

        HttpResponse<String> first = refund(chargeId, r1 + ":refund:1", 30000);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(json(first).path("refundedMinor").asLong()).isEqualTo(30000);

        assertRefused(refund(chargeId, r2 + ":refund:1", 20000), 409, "REFUND_EXCEEDS_CHARGE");
        HttpResponse<String> replay = refund(chargeId, r1 + ":refund:1", 30000);

        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(refunded(chargeId)).isEqualTo(30000);
    }

    @Test
    void concurrentRefundsWithDifferentKeysNeverExceedTheCharge() throws Exception {
        String chargeId = captured(object("p"), 45000);

        List<HttpResponse<String>> responses = together(IntStream.range(0, 12)
                .<Callable<HttpResponse<String>>>mapToObj(i ->
                        () -> refund(chargeId, object("r") + ":refund:1", 10000))
                .toList());

        assertThat(responses.stream().filter(r -> r.statusCode() == 200)).hasSize(4);
        assertThat(responses.stream().filter(r -> r.statusCode() == 409)).hasSize(8);
        assertThat(refunded(chargeId)).isEqualTo(40000);
    }

    /** The attempt number rises only after a refusal. If a caller gets that wrong, money still moves once. */
    @Test
    void aLaterAttemptNumberAfterASuccessIsAReplayNotASecondRefund() throws Exception {
        String chargeId = captured(object("p"), 45000);
        String r = object("r");

        List<HttpResponse<String>> responses = together(IntStream.rangeClosed(1, 10)
                .<Callable<HttpResponse<String>>>mapToObj(n -> () -> refund(chargeId, r + ":refund:" + n, 10000))
                .toList());

        assertThat(responses).allSatisfy(res -> assertThat(res.statusCode()).isEqualTo(200));
        assertThat(responses.stream().map(HttpResponse::body).distinct()).hasSize(1);
        assertThat(refunded(chargeId)).isEqualTo(10000);
    }

    @Test
    void aLaterAuthorizeAttemptAfterASuccessCreatesNoSecondChargeAndKeepsItsToken() {
        String p = object("p");
        HttpResponse<String> first = authorize(p + ":authorize:1", token(), 45000);
        String unused = token();

        HttpResponse<String> second = authorize(p + ":authorize:2", unused, 45000);

        assertThat(second.body()).isEqualTo(first.body());
        assertThat(charges(p)).isEqualTo(1);
        assertThat(consumedBy(unused)).isNull();
    }

    @Test
    void aKeyReusedForADifferentRequestIsAConflict() {
        String p = object("p");
        String chargeId = captured(p, 45000);
        String other = captured(object("p"), 45000);
        String r = object("r");
        assertThat(refund(chargeId, r + ":refund:1", 10000).statusCode()).isEqualTo(200);

        assertRefused(refund(chargeId, r + ":refund:1", 20000), 409, "IDEMPOTENCY_CONFLICT");
        assertRefused(refund(other, r + ":refund:1", 10000), 409, "IDEMPOTENCY_CONFLICT");
        // Also under a later attempt number of the same refund.
        assertRefused(refund(chargeId, r + ":refund:2", 20000), 409, "IDEMPOTENCY_CONFLICT");
        assertRefused(authorize(p + ":authorize:1", token(), 100), 409, "IDEMPOTENCY_CONFLICT");

        assertThat(refunded(chargeId)).isEqualTo(10000);
        assertThat(refunded(other)).isZero();
    }

    @Test
    void theKeyMustNameTheRoutesOperationAndTheChargesObject() {
        String p = object("p");
        String chargeId = authorized(p, 45000);

        assertRefused(capture(chargeId, null), 400, "IDEMPOTENCY_KEY_REQUIRED");
        for (String bad : new String[]{p, p + ":capture", p + ":capture:0", p + ":capture:01", p + ":capture:x",
                p + ":void:1", p + ":refund:1", ":capture:1", "a:b:capture:1"}) {
            assertRefused(capture(chargeId, bad), 400, "INVALID_IDEMPOTENCY_KEY");
        }
        // A tombstone covers {object}:{operation}; another object's key must not get round it.
        assertRefused(capture(chargeId, object("q") + ":capture:1"), 422, "KEY_MISMATCH");
        assertRefused(voidCharge(chargeId, object("q") + ":void:1"), 422, "KEY_MISMATCH");
        assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
    }

    @Test
    void badRequestsAreRefusedWithoutRecordingTheKey() {
        String p = object("p");
        String key = p + ":authorize:1";
        String token = token();
        for (String body : new String[]{
                authorizeBody(token, 0, "INR", inTenMinutes()), authorizeBody(token, -1, "INR", inTenMinutes()),
                authorizeBody(token, 100, "XXX", inTenMinutes()), authorizeBody("", 100, "INR", inTenMinutes()),
                "{\"token\":\"" + token + "\",\"currency\":\"INR\",\"captureBy\":\"" + inTenMinutes() + "\"}",
                "{\"token\":\"" + token + "\",\"amountMinor\":100,\"currency\":\"INR\"}"}) {
            assertRefused(post("/v1/charges", key, body), 422, "INVALID_REQUEST");
        }
        assertThat(post("/v1/charges", key, "{\"token\":\"" + token + "\",\"amountMinor\":1.9,\"currency\":\"INR\","
                + "\"captureBy\":\"" + inTenMinutes() + "\"}").statusCode()).isEqualTo(400);
        assertThat(operations(p + ":authorize")).isZero();
        assertThat(consumedBy(token)).isNull();

        String chargeId = captured(object("p"), 45000);
        assertRefused(refund(chargeId, object("r") + ":refund:1", 0), 422, "INVALID_REQUEST");
        assertThat(refund(chargeId, object("r") + ":refund:1", 1).statusCode()).isEqualTo(200);
        // The sum must not overflow into an error.
        assertRefused(refund(chargeId, object("r") + ":refund:1", Long.MAX_VALUE), 409, "REFUND_EXCEEDS_CHARGE");
    }

    /**
     * An error is not an answer: the effect and the operation row commit together or not at all, so
     * the same key can be sent again.
     */
    @Test
    void aFailureWhileRecordingTheOperationRollsTheEffectBack() {
        String p = object("p");
        String token = token();
        String captureObject = object("p");
        String toCapture = authorized(captureObject, 45000);
        String toRefund = captured(object("p"), 45000);
        String r = object("r");

        jdbc.execute("CREATE OR REPLACE FUNCTION sim_test_fail() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'injected'; END $$");
        jdbc.execute("CREATE TRIGGER sim_test_fail BEFORE INSERT ON sim_operation "
                + "FOR EACH ROW EXECUTE FUNCTION sim_test_fail()");
        try {
            assertThat(authorize(p + ":authorize:1", token, 45000).statusCode()).isEqualTo(500);
            assertThat(capture(toCapture, captureObject + ":capture:1").statusCode()).isEqualTo(500);
            assertThat(refund(toRefund, r + ":refund:1", 10000).statusCode()).isEqualTo(500);
        } finally {
            jdbc.execute("DROP TRIGGER sim_test_fail ON sim_operation");
        }

        assertThat(charges(p)).isZero();
        assertThat(consumedBy(token)).isNull();
        assertThat(status(toCapture)).isEqualTo("AUTHORIZED");
        assertThat(refunded(toRefund)).isZero();
        assertThat(byKey(r + ":refund:1").statusCode()).isEqualTo(404);

        assertThat(authorize(p + ":authorize:1", token, 45000).statusCode()).isEqualTo(200);
        assertThat(capture(toCapture, captureObject + ":capture:1").statusCode()).isEqualTo(200);
        assertThat(refund(toRefund, r + ":refund:1", 10000).statusCode()).isEqualTo(200);
        assertThat(refunded(toRefund)).isEqualTo(10000);
    }

    @Test
    void anUnknownChargeIsNotFound() {
        String p = object("p");
        String missing = UUID.randomUUID().toString();
        assertRefused(capture(missing, p + ":capture:1"), 404, "NOT_FOUND");
        assertRefused(voidCharge(missing, p + ":void:1"), 404, "NOT_FOUND");
        assertRefused(refund(missing, p + ":refund:1", 1), 404, "NOT_FOUND");
        assertThat(byKey(p + ":capture:1").statusCode()).isEqualTo(404);
    }

    private int operations(String scope) {
        return jdbc.queryForObject("SELECT count(*) FROM sim_operation WHERE scope = ?", Integer.class, scope);
    }

    private static <T> List<Callable<T>> repeat(int times, Callable<T> task) {
        return IntStream.range(0, times).mapToObj(i -> task).toList();
    }
}
