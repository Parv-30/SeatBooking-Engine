package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** The defaults: the header is ignored; per-operation settings apply to cards with no scenario. */
@TestPropertySource(properties = {"sim.scenario.capture=ERROR_500_NOT_APPLIED", "sim.scenario.refund=DECLINE"})
class ScenarioConfigIT extends ChargeApiSupport {

    @Test
    void theHeaderIsIgnoredUnlessEnabled() {
        for (String scenario : new String[] {"DECLINE", "ERROR_500_NOT_APPLIED", "NOPE"}) {
            String objectId = object("off");

            HttpResponse<String> response = send(internal, "POST", "/v1/charges",
                    authorizeBody(token(), 45000, "INR", inTenMinutes()), "X-Sim-Service-Key", SERVICE_KEY,
                    "Content-Type", "application/json", "Idempotency-Key", objectId + ":authorize:1",
                    "X-Sim-Scenario", scenario);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(json(response).path("status").asString()).isEqualTo("AUTHORIZED");
        }
    }

    @Test
    void theSettingAppliesPerOperation() {
        String objectId = object("cfg");
        String chargeId = authorized(objectId, 45000);

        assertRefused(capture(chargeId, objectId + ":capture:1"), 500, "SIM_ERROR");

        assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
        assertThat(voidCharge(chargeId, objectId + ":void:1").statusCode()).isEqualTo(200);
    }

    @Test
    void theCardComesBeforeTheSetting() {
        String objectId = object("cfg");
        String token = tokens.create("0341", "VISA", TestCards.scenario("4000000000000341")).token();
        String chargeId = json(authorize(objectId + ":authorize:1", token, 45000)).path("chargeId").asString();

        // The card's capture scenario applies and then succeeds; the setting would never capture.
        assertRefused(capture(chargeId, objectId + ":capture:1"), 500, "SIM_ERROR");
        assertThat(capture(chargeId, objectId + ":capture:1").statusCode()).isEqualTo(200);
        // It says nothing about refunds, so the refund setting applies.
        assertRefused(refund(chargeId, object("r") + ":refund:1", 100), 409, "DECLINED");
    }
}
