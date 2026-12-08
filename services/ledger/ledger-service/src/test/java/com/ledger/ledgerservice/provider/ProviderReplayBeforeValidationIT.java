package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.ProviderError;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** The create and read endpoints: replay first, then validation, and who may see what. */
class ProviderReplayBeforeValidationIT extends ProviderITBase {

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains("\"code\":\"" + code + "\"");
    }

    @Test
    void aReplayIsAnsweredBeforeAnyValidation() {
        HttpResponse<String> first = create("key-1", createBody(REFERENCE, 45000));
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        assertThat(first.headers().firstValue("X-Idempotent-Replay")).isEmpty();
        jdbc.update("UPDATE provider_payment SET capture_by = now() - interval '1 hour'");

        HttpResponse<String> replay = create("key-1",
                createBody(REFERENCE, "45000", "not-a-token", "2020-01-01T00:00:00Z"));

        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(replay.headers().firstValue("X-Idempotent-Replay")).contains("true");
        assertThat(field(replay, "paymentId")).isEqualTo(field(first, "paymentId"));
        assertError(create("key-1", createBody(REFERENCE, 46000)), 409, "IDEMPOTENCY_CONFLICT");
        assertError(create("key-2", createBody(REFERENCE, 45000)), 409, "REFERENCE_ALREADY_USED");
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isEqualTo(1);
    }

    @Test
    void aNewPaymentNeedsALiveDeadlineAndAWellFormedToken() {
        String future = Instant.now().plusSeconds(600).toString();
        assertError(create("k", createBody(REFERENCE, "45000", TOKEN, "2020-01-01T00:00:00Z")),
                422, "CAPTURE_DEADLINE_PASSED");
        for (String token : List.of("not-a-token", "tok_short", "tok_" + "a".repeat(65), "tok_0123456789abc-ef")) {
            assertError(create("k", createBody(REFERENCE, "45000", token, future)), 422, "INVALID_TOKEN");
        }
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isZero();
    }

    @Test
    void amountsAreWholePositiveIntegersAndTheShapeIsStrict() {
        String future = Instant.now().plusSeconds(600).toString();
        for (String amount : List.of("45000.5", "45000.0", "4.5e4", "\"45000\"", "0", "-1",
                "99999999999999999999", "null", "true")) {
            assertError(create("k", createBody(REFERENCE, amount, TOKEN, future)), 400, "INVALID_REQUEST");
        }
        String good = createBody(REFERENCE, 45000);
        for (String body : List.of("", "not json", "[]", good + " x", good.replace("\"INR\"", "\"USD\""),
                good.replace("\"CARD\"", "\"WALLET\""), good.replace("\"captureBy\"", "\"captureAt\""),
                good.replace(REFERENCE, "a/b"), good.replace(REFERENCE, "r".repeat(256)),
                good.replace(REFERENCE, ""))) {
            assertError(create("k", body), 400, "INVALID_REQUEST");
        }
        assertError(create("k".repeat(256), good), 400, "INVALID_REQUEST");
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isZero();
    }

    @Test
    void anAmountAboveTheMaximumIsRefused() {
        String future = Instant.now().plusSeconds(600).toString();
        for (String amount : List.of("10000000001", Long.toString(Long.MAX_VALUE))) {
            assertError(create("k", createBody(REFERENCE, amount, TOKEN, future)), 400, "INVALID_REQUEST");
        }
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isZero();
        assertThat(create("k", createBody(REFERENCE, "10000000000", TOKEN, future)).statusCode()).isEqualTo(201);
    }

    /** A second value would silently win over the first. */
    @Test
    void duplicateJsonKeysAreRefused() {
        String good = createBody(REFERENCE, 45000);
        for (String body : List.of(
                good.replace("\"currency\"", "\"amountMinor\":1,\"currency\""),
                good.replace("\"type\":\"CARD\"", "\"type\":\"CARD\",\"type\":\"CARD\""),
                good.replace("\"bookingId\":", "\"bookingId\":\"x\",\"bookingId\":"))) {
            assertError(create("k", body), 400, "INVALID_REQUEST");
        }
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isZero();
    }

    @Test
    void metadataIsBoundedSoTheWebhookStaysSmall() {
        String good = createBody(REFERENCE, 45000);
        String entry = "{\"bookingId\":\"" + REFERENCE + "\"}";
        for (String metadata : List.of("{\"note\":\"" + "x".repeat(4100) + "\"}",
                "{\"note\":\"" + "\\u0001".repeat(700) + "\"}", "{\"n\":1}", "{\"n\":{}}", "[]", "\"x\"",
                "{\"n\":\"\\u0000\"}")) {
            assertError(create("k", good.replace(entry, metadata)), 400, "INVALID_REQUEST");
        }

        // The largest accepted metadata and reference.
        String reference = "r".repeat(255);
        String largest = createBody(reference, 45000).replace("{\"bookingId\":\"" + reference + "\"}",
                "{\"note\":\"" + "x".repeat(4096 - "{\"note\":\"\"}".length()) + "\"}");
        HttpResponse<String> response = create("k", largest);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        UUID id = UUID.fromString(field(response, "paymentId"));
        setStatus(id, "CAPTURED");
        assertThat(posting.post(id)).isEqualTo(PaymentPostingService.PostOutcome.POSTED);
        assertThat(count("SELECT octet_length(body) FROM webhook_event")).isLessThan(8 * 1024);
    }

    @Test
    void createAndResolveNeedAnIdempotencyKey() {
        for (String key : new String[]{null, "  "}) {
            assertError(create(key, createBody(REFERENCE, 45000)), 400, "IDEMPOTENCY_KEY_REQUIRED");
            assertError(resolve(REFERENCE, key), 400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        assertThat(count("SELECT COUNT(*) FROM reference_tombstone")).isZero();
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isZero();
    }

    @Test
    void anUnknownOrForeignObjectIsNotFound() {
        jdbc.update("INSERT INTO merchant (merchant_id, webhook_url) VALUES ('other', 'http://127.0.0.1:1') "
                + "ON CONFLICT DO NOTHING");
        UUID foreign = payments.insertOrReplay("other", "k", request(REFERENCE, 45000)).payment().paymentId();

        for (String path : List.of("/v1/payments/" + foreign, "/v1/payments/" + UUID.randomUUID(),
                "/v1/payments/not-a-uuid", "/v1/payments/by-reference/" + REFERENCE,
                "/v1/payments/by-reference/unknown")) {
            assertError(get(path), 404, "NOT_FOUND");
        }
    }

    @Test
    void resolveTombstonesAnUnusedReferenceAndReportsAnExistingPayment() {
        assertError(resolve("unused", "k"), 409, "REFERENCE_TOMBSTONED");
        assertError(resolve("unused", "k"), 409, "REFERENCE_TOMBSTONED");
        assertError(create("k1", createBody("unused", 45000)), 409, "REFERENCE_TOMBSTONED");
        assertThat(count("SELECT COUNT(*) FROM reference_tombstone")).isEqualTo(1);

        create("k2", createBody(REFERENCE, 45000));
        // A PROCESSING payment is forced at the gateway (CardPaymentIT); the others are only reported.
        for (String stored : List.of("CAPTURED", "VOID_PENDING")) {
            jdbc.update("UPDATE provider_payment SET status = ?", stored);
            HttpResponse<String> response = resolve(REFERENCE, "k");
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(field(response, "status")).isEqualTo("processing");
            assertThat(jdbc.queryForObject("SELECT status FROM provider_payment", String.class)).isEqualTo(stored);
        }
        assertThat(count("SELECT COUNT(*) FROM reference_tombstone")).isEqualTo(1);
    }

    @Test
    void concurrentRetriesOfOneKeyCreateOnePayment() {
        for (int round = 0; round < 10; round++) {
            String reference = "ref-" + round;
            List<Callable<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tasks.add(() -> payments.insertOrReplay("seatflow", "key-" + reference, request(reference, 45000)));
            }

            List<Object> results = race(tasks);

            assertThat(results).allMatch(r -> r instanceof PaymentService.Created);
            assertThat(results).filteredOn(r -> !((PaymentService.Created) r).replayed()).hasSize(1);
            assertThat(results).extracting(r -> ((PaymentService.Created) r).payment().paymentId())
                    .containsOnly(((PaymentService.Created) results.get(0)).payment().paymentId());
        }
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isEqualTo(10);
    }

    /** The reference lock does not serialize these: only the unique key does. */
    @Test
    void oneKeyRacedOverTwoReferencesIsAConflictNotAnError() {
        for (int round = 0; round < 30; round++) {
            String key = "shared-" + round;

            List<Object> results = race(List.of(
                    () -> payments.insertOrReplay("seatflow", key, request(key + "-a", 45000)),
                    () -> payments.insertOrReplay("seatflow", key, request(key + "-b", 45000))));

            assertThat(results).filteredOn(r -> r instanceof PaymentService.Created).hasSize(1);
            assertThat(results)
                    .filteredOn(r -> r instanceof ProviderError e && e.code().equals("IDEMPOTENCY_CONFLICT"))
                    .as("%s", results).hasSize(1);
        }
        assertThat(count("SELECT COUNT(*) FROM provider_payment")).isEqualTo(30);
    }

    @Test
    void theCardTokenIsStoredButNeverAnswered() {
        HttpResponse<String> response = create("k", createBody(REFERENCE, 45000));

        assertThat(response.body()).doesNotContain(TOKEN, "cardToken", "ledgerTransactionId", "failureCode", "null")
                .contains("\"method\":{\"type\":\"CARD\"}");
        assertThat(jdbc.queryForObject("SELECT card_token FROM provider_payment", String.class)).isEqualTo(TOKEN);
        assertThat(get("/v1/payments/" + field(response, "paymentId")).body()).isEqualTo(response.body());
        assertThat(get("/v1/payments/by-reference/" + REFERENCE).body()).isEqualTo(response.body());
    }

    @Test
    void theViewHidesInternalStates() {
        create("k", createBody(REFERENCE, 45000));
        record Shown(String stored, String status, boolean attention) {
        }
        for (Shown shown : List.of(new Shown("PROCESSING", "processing", false),
                new Shown("CAPTURED", "processing", false), new Shown("VOID_PENDING", "processing", false),
                new Shown("VOID_ESCALATED", "processing", true), new Shown("FAILED", "failed", false))) {
            boolean failed = shown.stored().equals("FAILED");
            jdbc.update("UPDATE provider_payment SET status = ?, failure_code = ?",
                    shown.stored(), failed ? "DECLINED" : null);

            String body = get("/v1/payments/by-reference/" + REFERENCE).body();

            assertThat(body).as(shown.stored()).contains("\"status\":\"" + shown.status() + "\"",
                    "\"attention\":" + shown.attention());
            assertThat(body.contains("\"failureCode\":\"DECLINED\"")).as(shown.stored()).isEqualTo(failed);
        }
    }
}
