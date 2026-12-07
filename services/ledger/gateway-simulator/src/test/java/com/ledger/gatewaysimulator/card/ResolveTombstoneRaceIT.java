package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

class ResolveTombstoneRaceIT extends ChargeApiSupport {

    @Test
    void captureRacingResolveEndsCapturedOrTombstonedNeverBoth() throws Exception {
        int captureWon = 0;
        int resolveWon = 0;
        for (int i = 0; i < 100; i++) {
            String p = object("p");
            String chargeId = authorized(p, 45000);
            String key = p + ":capture:1";
            // Most rounds start together; a few give one side a head start so both orders occur.
            int captureDelay = i % 10 == 0 ? 30 : 0;
            int resolveDelay = i % 10 == 5 ? 30 : 0;
            List<Callable<HttpResponse<String>>> race = List.of(
                    () -> {
                        Thread.sleep(captureDelay);
                        return capture(chargeId, key);
                    },
                    () -> {
                        Thread.sleep(resolveDelay);
                        return resolve(key);
                    });

            List<HttpResponse<String>> results = together(race);

            HttpResponse<String> capture = results.get(0);
            HttpResponse<String> resolution = results.get(1);
            assertThat(resolution.statusCode()).isEqualTo(200);
            String reported = json(resolution).path("status").asString();
            if (status(chargeId).equals("CAPTURED")) {
                captureWon++;
                assertThat(capture.statusCode()).as("round %d", i).isEqualTo(200);
                assertThat(reported).isEqualTo("SUCCEEDED");
                assertThat(tombstones(p + ":capture")).isZero();
            } else {
                resolveWon++;
                assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
                assertRefused(capture, 409, "KEY_TOMBSTONED");
                assertThat(reported).isEqualTo("TOMBSTONED");
                assertThat(tombstones(p + ":capture")).isEqualTo(1);
                assertRefused(capture(chargeId, p + ":capture:2"), 409, "KEY_TOMBSTONED");
                assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
            }
        }
        assertThat(captureWon).isPositive();
        assertThat(resolveWon).isPositive();
    }

    @Test
    void aTombstoneKillsEveryAttemptAndIsReportedStably() {
        String p = object("p");
        String chargeId = authorized(p, 45000);

        HttpResponse<String> resolution = resolve(p + ":capture:1");

        assertThat(json(resolution).path("key").asString()).isEqualTo(p + ":capture:1");
        assertThat(json(resolution).path("status").asString()).isEqualTo("TOMBSTONED");
        assertThat(json(resolution).path("httpStatus").asInt()).isEqualTo(409);
        assertThat(json(resolution).path("response").path("code").asString()).isEqualTo("KEY_TOMBSTONED");
        assertThat(resolve(p + ":capture:1").body()).isEqualTo(resolution.body());
        assertThat(byKey(p + ":capture:1").body()).isEqualTo(resolution.body());
        assertThat(json(byKey(p + ":capture:7")).path("status").asString()).isEqualTo("TOMBSTONED");
        assertRefused(capture(chargeId, p + ":capture:1"), 409, "KEY_TOMBSTONED");
        assertRefused(capture(chargeId, p + ":capture:2"), 409, "KEY_TOMBSTONED");
        assertThat(status(chargeId)).isEqualTo("AUTHORIZED");
        // Only that operation is dead: the authorization left behind is still voidable.
        assertThat(voidCharge(chargeId, p + ":void:1").statusCode()).isEqualTo(200);
    }

    @Test
    void aTombstonedAuthorizeCreatesNothingAndLeavesTheTokenUnused() {
        String p = object("p");
        String token = token();
        assertThat(resolve(p + ":authorize:1").statusCode()).isEqualTo(200);

        assertRefused(authorize(p + ":authorize:1", token, 45000), 409, "KEY_TOMBSTONED");

        assertThat(charges(p)).isZero();
        assertThat(consumedBy(token)).isNull();
    }

    @Test
    void resolveReportsASuccessOfAnotherAttemptInsteadOfTombstoning() {
        String p = object("p");
        captured(p, 45000);

        HttpResponse<String> resolution = resolve(p + ":capture:2");

        assertThat(json(resolution).path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(json(resolution).path("key").asString()).isEqualTo(p + ":capture:1");
        assertThat(tombstones(p + ":capture")).isZero();
    }

    @Test
    void resolveOfARefusedKeyReportsTheRefusal() {
        String p = object("p");
        String chargeId = authorized(p, 45000);
        jdbc.update("UPDATE sim_charge SET capture_by = now() - interval '1 second' WHERE charge_id = ?::uuid",
                chargeId);
        assertRefused(capture(chargeId, p + ":capture:1"), 409, "CAPTURE_DEADLINE_PASSED");

        HttpResponse<String> resolution = resolve(p + ":capture:1");

        assertThat(json(resolution).path("status").asString()).isEqualTo("REFUSED");
        assertThat(json(resolution).path("httpStatus").asInt()).isEqualTo(409);
        assertThat(tombstones(p + ":capture")).isZero();
    }

    /** A caller holding a stale attempt number must not read "refused" as "never captured". */
    @Test
    void resolveOfARefusedAttemptReportsALaterSuccess() {
        String p = object("p");
        String chargeId = authorized(p, 45000);
        jdbc.update("UPDATE sim_charge SET capture_by = now() - interval '1 second' WHERE charge_id = ?::uuid",
                chargeId);
        assertRefused(capture(chargeId, p + ":capture:1"), 409, "CAPTURE_DEADLINE_PASSED");
        jdbc.update("UPDATE sim_charge SET capture_by = now() + interval '1 minute' WHERE charge_id = ?::uuid",
                chargeId);
        assertThat(capture(chargeId, p + ":capture:2").statusCode()).isEqualTo(200);

        HttpResponse<String> resolution = resolve(p + ":capture:1");

        assertThat(json(resolution).path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(json(resolution).path("key").asString()).isEqualTo(p + ":capture:2");
        assertThat(tombstones(p + ":capture")).isZero();
        // The attempt itself keeps its own answer.
        assertThat(json(byKey(p + ":capture:1")).path("status").asString()).isEqualTo("REFUSED");
        assertRefused(capture(chargeId, p + ":capture:1"), 409, "CAPTURE_DEADLINE_PASSED");
    }

    @Test
    void resolveRefusesAKeyItCannotRead() {
        assertRefused(resolve("nonsense"), 400, "INVALID_IDEMPOTENCY_KEY");
        assertRefused(resolve("p:transfer:1"), 400, "INVALID_IDEMPOTENCY_KEY");
    }

    private int tombstones(String scope) {
        return jdbc.queryForObject("SELECT count(*) FROM sim_tombstone WHERE scope = ?", Integer.class, scope);
    }
}
