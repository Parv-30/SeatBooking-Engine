package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Every failure scenario against every card operation: answer, charge state and what by-key knows. */
@TestPropertySource(properties = {"sim.timeout-ms=500", "sim.scenario-header.enabled=true"})
class FailureScenarioMatrixIT extends ChargeApiSupport {

    private static final Duration CLIENT_TIMEOUT = Duration.ofMillis(200);

    private final HttpClient client = HttpClient.newHttpClient();

    enum Op { AUTHORIZE, CAPTURE, VOID, REFUND }

    /** One operation ready to be sent, as often as a test likes, under one key. */
    private final class Call {
        final Op op;
        final String objectId = object("m");
        final String key;
        final String path;
        final String body;
        final String token;
        final String chargeId;

        Call(Op op) {
            this.op = op;
            key = objectId + ":" + op.name().toLowerCase() + ":1";
            switch (op) {
                case AUTHORIZE -> {
                    chargeId = null;
                    token = token();
                    path = "/v1/charges";
                    body = authorizeBody(token, 45000, "INR", inTenMinutes());
                }
                case CAPTURE -> {
                    chargeId = authorized(objectId, 45000);
                    token = null;
                    path = "/v1/charges/" + chargeId + "/capture";
                    body = "{}";
                }
                case VOID -> {
                    chargeId = authorized(objectId, 45000);
                    token = null;
                    path = "/v1/charges/" + chargeId + "/void";
                    body = "{}";
                }
                default -> {
                    chargeId = captured(objectId, 45000);
                    token = null;
                    path = "/v1/charges/" + chargeId + "/refunds";
                    body = "{\"amountMinor\":30000}";
                }
            }
        }

        HttpResponse<String> send(String scenario) {
            return post(path, key, body, scenario);
        }

        void assertApplied() {
            switch (op) {
                case AUTHORIZE -> assertThat(chargeStatuses(objectId)).containsExactly("AUTHORIZED");
                case CAPTURE -> assertThat(status(chargeId)).isEqualTo("CAPTURED");
                case VOID -> assertThat(status(chargeId)).isEqualTo("VOIDED");
                case REFUND -> assertThat(refunded(chargeId)).isEqualTo(30000);
            }
        }

        void assertUntouched() {
            switch (op) {
                case AUTHORIZE -> {
                    assertThat(chargeStatuses(objectId)).isEmpty();
                    assertThat(consumedBy(token)).isNull();
                }
                case CAPTURE, VOID -> assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
                case REFUND -> assertThat(refunded(chargeId)).isZero();
            }
        }
    }

    static Stream<Arguments> operations() {
        return Arrays.stream(Op.values()).map(Arguments::of);
    }

    static Stream<Arguments> declines() {
        return Arrays.stream(Op.values()).flatMap(op -> Stream.of(
                Arguments.of(op, "DECLINE", "DECLINED"),
                Arguments.of(op, "INSUFFICIENT_FUNDS", "INSUFFICIENT_FUNDS")));
    }

    @ParameterizedTest
    @MethodSource("operations")
    void success(Op op) {
        Call call = new Call(op);

        assertThat(call.send("SUCCESS").statusCode()).isEqualTo(200);

        call.assertApplied();
        assertOperation(call.key, "SUCCEEDED");
    }

    @ParameterizedTest
    @MethodSource("declines")
    void declineIsAStoredRefusal(Op op, String scenario, String code) {
        Call call = new Call(op);

        HttpResponse<String> response = call.send(scenario);

        if (op == Op.AUTHORIZE) {
            // The card network answers an authorization: there is a charge, and it is declined.
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(json(response).path("status").asString()).isEqualTo("DECLINED");
            assertThat(json(response).path("declineCode").asString()).isEqualTo(code);
            assertThat(json(response).path("chargeId").asString()).isNotBlank();
            assertThat(chargeStatuses(call.objectId)).containsExactly("DECLINED");
        } else {
            assertRefused(response, 409, code);
            call.assertUntouched();
        }
        assertOperation(call.key, "REFUSED");
        assertThat(json(resolve(call.key)).path("status").asString()).isEqualTo("REFUSED");
        // The key keeps its answer, whatever the next request asks for.
        assertThat(json(call.send("SUCCESS"))).isEqualTo(json(response));
    }

    @ParameterizedTest
    @MethodSource("operations")
    void timeoutApplied(Op op) {
        Call call = new Call(op);

        assertThatThrownBy(() -> impatient(call, "TIMEOUT_APPLIED")).isInstanceOf(HttpTimeoutException.class);

        awaitOperation(call.key);
        call.assertApplied();
        assertReplaySucceeds(call, "TIMEOUT_APPLIED");
    }

    @ParameterizedTest
    @MethodSource("operations")
    void timeoutNotApplied(Op op) throws Exception {
        Call call = new Call(op);

        assertThatThrownBy(() -> impatient(call, "TIMEOUT_NOT_APPLIED")).isInstanceOf(HttpTimeoutException.class);

        assertThat(byKey(call.key).statusCode()).isEqualTo(404);
        Thread.sleep(700); // past the stall: nothing arrives late
        assertThat(byKey(call.key).statusCode()).isEqualTo(404);
        call.assertUntouched();
    }

    /** A caller that waits out the stall still learns nothing. */
    @ParameterizedTest
    @MethodSource("operations")
    void aStalledAnswerIsA504(Op op) {
        assertRefused(new Call(op).send("TIMEOUT_APPLIED"), 504, "SIM_TIMEOUT");
        assertRefused(new Call(op).send("TIMEOUT_NOT_APPLIED"), 504, "SIM_TIMEOUT");
    }

    @ParameterizedTest
    @MethodSource("operations")
    void error500Applied(Op op) {
        Call call = new Call(op);

        assertRefused(call.send("ERROR_500_APPLIED"), 500, "SIM_ERROR");

        assertOperation(call.key, "SUCCEEDED");
        call.assertApplied();
        assertReplaySucceeds(call, "ERROR_500_APPLIED");
    }

    @ParameterizedTest
    @MethodSource("operations")
    void error500NotApplied(Op op) {
        Call call = new Call(op);

        assertRefused(call.send("ERROR_500_NOT_APPLIED"), 500, "SIM_ERROR");

        assertThat(byKey(call.key).statusCode()).isEqualTo(404);
        call.assertUntouched();
        assertThat(call.send("SUCCESS").statusCode()).isEqualTo(200);
        call.assertApplied();
    }

    @ParameterizedTest
    @MethodSource("operations")
    void slow(Op op) {
        Call call = new Call(op);
        long started = System.nanoTime();

        assertThat(call.send("SLOW:300").statusCode()).isEqualTo(200);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        call.assertApplied();
        assertOperation(call.key, "SUCCEEDED");
    }

    @ParameterizedTest
    @MethodSource("operations")
    void unknownThenSuccess(Op op) {
        Call call = new Call(op);

        assertRefused(call.send("UNKNOWN_THEN_SUCCESS"), 500, "SIM_ERROR");

        assertOperation(call.key, "SUCCEEDED");
        call.assertApplied();
        assertReplaySucceeds(call, "UNKNOWN_THEN_SUCCESS");
    }

    @Test
    void aRefusedCaptureMayBeFollowedByTheNextAttempt() {
        String objectId = object("m");
        String chargeId = authorized(objectId, 45000);
        String path = "/v1/charges/" + chargeId + "/capture";
        assertRefused(post(path, objectId + ":capture:1", "{}", "DECLINE"), 409, "DECLINED");

        assertThat(capture(chargeId, objectId + ":capture:2").statusCode()).isEqualTo(200);
        assertThat(status(chargeId)).isEqualTo("CAPTURED");
    }

    // Test cards: the number picks the scenario, with no header.

    @ParameterizedTest
    @MethodSource("decliningCards")
    void decliningCard(String number, String code) {
        String objectId = object("card");

        HttpResponse<String> response = authorize(objectId + ":authorize:1", cardToken(number), 45000);

        assertThat(json(response).path("status").asString()).isEqualTo("DECLINED");
        assertThat(json(response).path("declineCode").asString()).isEqualTo(code);
        assertOperation(objectId + ":authorize:1", "REFUSED");
    }

    static Stream<Arguments> decliningCards() {
        return Stream.of(Arguments.of("4000000000000002", "DECLINED"),
                Arguments.of("4000000000009995", "INSUFFICIENT_FUNDS"));
    }

    @Test
    void successCard() {
        String objectId = object("card");
        String chargeId = authorizedWith("4111111111111111", objectId);

        assertThat(capture(chargeId, objectId + ":capture:1").statusCode()).isEqualTo(200);
        assertThat(refund(chargeId, object("r") + ":refund:1", 45000).statusCode()).isEqualTo(200);
    }

    @Test
    void captureTimeoutAppliedCard() {
        String objectId = object("card");
        String chargeId = authorizedWith("4000000000000119", objectId);
        String key = objectId + ":capture:1";

        assertRefused(capture(chargeId, key), 504, "SIM_TIMEOUT");

        assertThat(status(chargeId)).isEqualTo("CAPTURED");
        assertOperation(key, "SUCCEEDED");
        assertThat(capture(chargeId, key).statusCode()).isEqualTo(200);
    }

    @Test
    void captureTimeoutNotAppliedCard() {
        String objectId = object("card");
        String chargeId = authorizedWith("4000000000000127", objectId);
        String key = objectId + ":capture:1";

        assertRefused(capture(chargeId, key), 504, "SIM_TIMEOUT");
        assertRefused(capture(chargeId, key), 504, "SIM_TIMEOUT");

        assertThat(byKey(key).statusCode()).isEqualTo(404);
        assertThat(json(resolve(key)).path("status").asString()).isEqualTo("TOMBSTONED");
        assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
        // The card's scenario is capture only: the left-over authorization can be voided.
        assertThat(voidCharge(chargeId, objectId + ":void:1").statusCode()).isEqualTo(200);
    }

    @Test
    void voidErrorCard() {
        String objectId = object("card");
        String chargeId = authorizedWith("4000000000000259", objectId);
        assertThat(capture(chargeId, objectId + ":capture:1").statusCode()).isEqualTo(200);

        assertRefused(voidCharge(chargeId, objectId + ":void:1"), 500, "SIM_ERROR");

        assertThat(byKey(objectId + ":void:1").statusCode()).isEqualTo(404);
        assertThat(status(chargeId)).isEqualTo("CAPTURED");
        assertThat(refund(chargeId, objectId + ":void-refund:1", 45000).statusCode()).isEqualTo(200);
    }

    @Test
    void refundDeclinedCard() {
        String objectId = object("card");
        String chargeId = authorizedWith("4000000000000267", objectId);
        assertThat(capture(chargeId, objectId + ":capture:1").statusCode()).isEqualTo(200);

        assertRefused(refund(chargeId, object("r") + ":refund:1", 100), 409, "DECLINED");
        assertRefused(refund(chargeId, objectId + ":void-refund:1", 45000), 409, "DECLINED");

        assertThat(refunded(chargeId)).isZero();
    }

    @Test
    void captureUnknownThenSuccessCard() {
        String objectId = object("card");
        String chargeId = authorizedWith("4000000000000341", objectId);
        String key = objectId + ":capture:1";

        assertRefused(capture(chargeId, key), 500, "SIM_ERROR");
        HttpResponse<String> replay = capture(chargeId, key);

        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(json(replay).path("status").asString()).isEqualTo("CAPTURED");
    }

    @Test
    void theHeaderOverridesTheCard() {
        String objectId = object("card");

        HttpResponse<String> response = post("/v1/charges", objectId + ":authorize:1",
                authorizeBody(cardToken("4000000000000002"), 45000, "INR", inTenMinutes()), "SUCCESS");

        assertThat(json(response).path("status").asString()).isEqualTo("AUTHORIZED");
    }

    @ParameterizedTest
    @MethodSource("badScenarios")
    void anUnknownHeaderValueIsRefusedAndNotRecorded(String scenario) {
        Call call = new Call(Op.CAPTURE);

        assertRefused(call.send(scenario), 400, "INVALID_SCENARIO");

        assertThat(byKey(call.key).statusCode()).isEqualTo(404);
        call.assertUntouched();
    }

    static List<String> badScenarios() {
        return List.of("NOPE", "SLOW", "SLOW:", "SLOW:abc", "SLOW:-1", "DECLINE:5");
    }

    private String cardToken(String number) {
        return tokens.create(number.substring(number.length() - 4), "VISA", TestCards.scenario(number)).token();
    }

    private String authorizedWith(String number, String objectId) {
        HttpResponse<String> response = authorize(objectId + ":authorize:1", cardToken(number), 45000);
        assertThat(json(response).path("status").asString()).as(response.body()).isEqualTo("AUTHORIZED");
        return json(response).path("chargeId").asString();
    }

    private HttpResponse<String> post(String path, String key, String body, String scenario) {
        return send(internal, "POST", path, body, "X-Sim-Service-Key", SERVICE_KEY,
                "Content-Type", "application/json", "Idempotency-Key", key, "X-Sim-Scenario", scenario);
    }

    /** As {@link Call#send}, giving up before the stall ends. */
    private HttpResponse<String> impatient(Call call, String scenario) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + internal + call.path))
                .timeout(CLIENT_TIMEOUT)
                .headers("X-Sim-Service-Key", SERVICE_KEY, "Content-Type", "application/json",
                        "Idempotency-Key", call.key, "X-Sim-Scenario", scenario)
                .POST(HttpRequest.BodyPublishers.ofString(call.body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void assertReplaySucceeds(Call call, String scenario) {
        HttpResponse<String> replay = call.send(scenario);
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(json(replay)).isEqualTo(json(byKey(call.key)).path("response"));
        call.assertApplied();
    }

    private void assertOperation(String key, String status) {
        HttpResponse<String> response = byKey(key);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode operation = json(response);
        assertThat(operation.path("status").asString()).isEqualTo(status);
    }

    private void awaitOperation(String key) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (byKey(key).statusCode() == 404 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertOperation(key, "SUCCEEDED");
    }

    private List<String> chargeStatuses(String objectId) {
        return jdbc.queryForList("SELECT status FROM sim_charge WHERE object_id = ?", String.class, objectId);
    }
}
