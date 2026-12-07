package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

class ChargeStateIT extends ChargeApiSupport {

    @Test
    void inrIsAcceptedAndStoredAsAuthorized() {
        String p = object("p");
        String chargeId = authorized(p, 45000);

        var row = jdbc.queryForMap("SELECT object_id, amount_minor, currency, status, refunded_minor "
                + "FROM sim_charge WHERE charge_id = ?::uuid", chargeId);
        assertThat(row).containsEntry("object_id", p).containsEntry("amount_minor", 45000L)
                .containsEntry("currency", "INR").containsEntry("status", "AUTHORIZED")
                .containsEntry("refunded_minor", 0L);
    }

    @Test
    void theTokensTestCardScenarioIsKeptOnTheCharge() {
        String p = object("p");
        String token = tokens.create("0119", "VISA", "capture:TIMEOUT_APPLIED").token();
        String chargeId = json(authorize(p + ":authorize:1", token, 100)).path("chargeId").asString();

        assertThat(jdbc.queryForObject("SELECT scenario FROM sim_charge WHERE charge_id = ?::uuid",
                String.class, chargeId)).isEqualTo("capture:TIMEOUT_APPLIED");
    }

    @Test
    void anUnusableTokenIsRefusedAndTheNextAttemptMayUseAnother() {
        String p = object("p");

        HttpResponse<String> refused = authorize(p + ":authorize:1", "tok_unknown", 45000);

        assertRefused(refused, 422, "INVALID_TOKEN");
        assertThat(authorize(p + ":authorize:1", "tok_unknown", 45000).body()).isEqualTo(refused.body());
        assertThat(charges(p)).isZero();
        assertThat(authorize(p + ":authorize:2", token(), 45000).statusCode()).isEqualTo(200);
        assertThat(charges(p)).isEqualTo(1);
    }

    @Test
    void captureAfterTheDeadlineIsRefusedAndTheAuthorizationCanStillBeVoided() {
        String p = object("p");
        HttpResponse<String> auth = post("/v1/charges", p + ":authorize:1",
                authorizeBody(token(), 45000, "INR", Instant.now().minusSeconds(5)));
        String chargeId = json(auth).path("chargeId").asString();

        assertRefused(capture(chargeId, p + ":capture:1"), 409, "CAPTURE_DEADLINE_PASSED");

        assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
        assertThat(json(byKey(p + ":capture:1")).path("status").asString()).isEqualTo("REFUSED");
        assertThat(voidCharge(chargeId, p + ":void:1").statusCode()).isEqualTo(200);
        assertThat(status(chargeId)).isEqualTo("VOIDED");
    }

    @Test
    void anAuthorizedChargeCanBeVoidedAndThenNeitherCapturedNorRefunded() {
        String p = object("p");
        String chargeId = authorized(p, 45000);

        HttpResponse<String> voided = voidCharge(chargeId, p + ":void:1");

        assertThat(voided.statusCode()).isEqualTo(200);
        assertThat(json(voided).path("status").asString()).isEqualTo("VOIDED");
        assertThat(voidCharge(chargeId, p + ":void:1").body()).isEqualTo(voided.body());
        assertRefused(capture(chargeId, p + ":capture:1"), 409, "NOT_AUTHORIZED");
        assertRefused(refund(chargeId, object("r") + ":refund:1", 1), 409, "NOT_CAPTURED");
        assertThat(status(chargeId)).isEqualTo("VOIDED");
    }

    @Test
    void anUnrefundedCaptureCanBeVoided() {
        String p = object("p");
        String chargeId = captured(p, 45000);

        assertThat(voidCharge(chargeId, p + ":void:1").statusCode()).isEqualTo(200);

        assertThat(status(chargeId)).isEqualTo("VOIDED");
        assertRefused(refund(chargeId, object("r") + ":refund:1", 1), 409, "NOT_CAPTURED");
    }

    @Test
    void aPartlyRefundedCaptureCannotBeVoided() {
        String p = object("p");
        String chargeId = captured(p, 45000);
        assertThat(refund(chargeId, object("r") + ":refund:1", 1000).statusCode()).isEqualTo(200);

        assertRefused(voidCharge(chargeId, p + ":void:1"), 409, "NOT_VOIDABLE");

        assertThat(status(chargeId)).isEqualTo("CAPTURED");
    }

    @Test
    void anUncapturedChargeCannotBeRefunded() {
        String chargeId = authorized(object("p"), 45000);

        assertRefused(refund(chargeId, object("r") + ":refund:1", 1), 409, "NOT_CAPTURED");
        assertThat(refunded(chargeId)).isZero();
    }

    /** The provider's "refund instead of void" path (Task 11) uses its own operation name. */
    @Test
    void theRefundRouteAlsoTakesAVoidRefundKeyOfTheChargesObject() {
        String p = object("p");
        String chargeId = captured(p, 45000);

        assertRefused(refund(chargeId, object("q") + ":void-refund:1", 45000), 422, "KEY_MISMATCH");
        assertThat(refund(chargeId, p + ":void-refund:1", 45000).statusCode()).isEqualTo(200);
        assertThat(refunded(chargeId)).isEqualTo(45000);
    }

    @Test
    void voidRacingARefundNeverDoesBoth() throws Exception {
        for (int i = 0; i < 30; i++) {
            String p = object("p");
            String chargeId = captured(p, 45000);
            String r = object("r");
            List<Callable<HttpResponse<String>>> race = List.of(
                    () -> voidCharge(chargeId, p + ":void:1"),
                    () -> refund(chargeId, r + ":refund:1", 1000));

            List<HttpResponse<String>> results = together(race);

            assertThat(results.stream().filter(res -> res.statusCode() == 200)).as("round %d", i).hasSize(1);
            if (status(chargeId).equals("VOIDED")) {
                assertThat(refunded(chargeId)).isZero();
            } else {
                assertThat(refunded(chargeId)).isEqualTo(1000);
            }
        }
    }

    @Test
    void captureRacingVoidAlwaysEndsVoided() throws Exception {
        for (int i = 0; i < 30; i++) {
            String p = object("p");
            String chargeId = authorized(p, 45000);
            List<Callable<HttpResponse<String>>> race = List.of(
                    () -> capture(chargeId, p + ":capture:1"),
                    () -> voidCharge(chargeId, p + ":void:1"));

            List<HttpResponse<String>> results = together(race);

            // The void wins either way (an unrefunded capture is voidable); the capture may lose.
            assertThat(results.get(1).statusCode()).as("round %d", i).isEqualTo(200);
            assertThat(status(chargeId)).isEqualTo("VOIDED");
        }
    }

    @Test
    void byKeyReportsTheStoredOutcome() {
        String p = object("p");
        String chargeId = captured(p, 45000);

        HttpResponse<String> found = byKey(p + ":capture:1");

        assertThat(found.statusCode()).isEqualTo(200);
        assertThat(json(found).path("key").asString()).isEqualTo(p + ":capture:1");
        assertThat(json(found).path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(json(found).path("httpStatus").asInt()).isEqualTo(200);
        assertThat(json(found).path("response").path("chargeId").asString()).isEqualTo(chargeId);
        assertThat(byKey(p + ":capture:2").statusCode()).isEqualTo(404);
        assertRefused(byKey("nonsense"), 400, "INVALID_IDEMPOTENCY_KEY");
    }
}
