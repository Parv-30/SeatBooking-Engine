package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Replays every fixture of {@code tests/contracts/{seat,provider}} against the real Seat and Ledger provider and
 * compares the status, the listed headers, {@code code} and the field names (D8). Ids, hold and fencing values and
 * ownership versions are replaced with the ones obtained here; state that ordinary calls cannot produce is arranged
 * with SQL as {@code tests/contracts/README.md} describes. A fixture that is neither replayed nor listed in
 * {@link #NOT_REPLAYED} fails the run.
 */
class ContractParityIT {

    private static final Stack STACK = Stack.get();

    /** tests/contracts/README.md: the fixtures that only stubs can serve. */
    private static final Map<String, String> NOT_REPLAYED = Map.of(
            "seat/reserve-internal", "an unexpected error cannot be produced on purpose",
            "seat/reserve-redis-unavailable", "with Redis down Seat soon answers GENERATION_RECOVERING",
            "provider/webhook-signature", "a signature test vector with fixture-only secrets, not an HTTP exchange");

    /** Response values the contract fixes, beyond field names. */
    private static final List<String> FIXED_VALUES = List.of("code", "status", "failureCode", "attention",
            "alreadyConfirmed", "amountMinor", "currency", "type");

    /** One replay: arranges the state, sends the fixture's request (with ids substituted) and returns the answer. */
    private interface Replay {
        Stack.Response run(Fixture fixture) throws Exception;
    }

    private record Fixture(String name, JsonNode request, JsonNode response) {
        String method() {
            return request.path("method").asText();
        }

        ObjectNode body() {
            return request.path("body").deepCopy();
        }
    }

    @TestFactory
    Stream<DynamicTest> everyFixtureIsReplayed() throws IOException {
        Map<String, Replay> replays = new LinkedHashMap<>();
        seat(replays);
        provider(replays);
        Path contracts = STACK.root.resolve("tests/contracts");
        List<String> files = new ArrayList<>();
        for (String folder : List.of("seat", "provider")) {
            try (Stream<Path> list = Files.list(contracts.resolve(folder))) {
                list.map(p -> folder + "/" + p.getFileName().toString().replace(".json", "")).sorted()
                        .forEach(files::add);
            }
        }
        List<String> expected = new ArrayList<>(replays.keySet());
        expected.addAll(NOT_REPLAYED.keySet());
        assertThat(files).as("every fixture is replayed or listed as not replayed, and nothing is listed twice")
                .containsExactlyInAnyOrderElementsOf(expected);
        return replays.entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getKey(), () -> {
            JsonNode json = Stack.JSON.readTree(contracts.resolve(e.getKey() + ".json").toFile());
            Fixture fixture = new Fixture(e.getKey(), json.path("request"), json.path("response"));
            compare(fixture, e.getValue().run(fixture));
        }));
    }

    private static void compare(Fixture fixture, Stack.Response actual) {
        JsonNode expected = fixture.response();
        assertThat(actual.status()).as("status: %s", actual).isEqualTo(expected.path("status").asInt());
        expected.path("headers").properties().forEach(header -> {
            String value = actual.header(header.getKey());
            assertThat(value).as("header %s: %s", header.getKey(), actual).isNotNull()
                    .startsWith(header.getValue().asText());
        });
        JsonNode body = expected.path("body");
        if (body.isNull()) {
            assertThat(actual.raw()).as("no body").isBlank();
            return;
        }
        assertThat(fields(actual.body(), "")).as("field names: %s", actual).isEqualTo(fields(body, ""));
        for (String name : FIXED_VALUES) {
            if (body.has(name) && !"<any>".equals(body.path(name).asText())) {
                assertThat(actual.body().path(name)).as("%s: %s", name, actual).isEqualTo(body.path(name));
            }
        }
    }

    /** Every field path of a JSON value; array elements share one path. */
    private static TreeSet<String> fields(JsonNode node, String path) {
        TreeSet<String> out = new TreeSet<>();
        if (node.isObject()) {
            node.properties().forEach(f -> {
                out.add(path + f.getKey());
                out.addAll(fields(f.getValue(), path + f.getKey() + "."));
            });
        } else if (node.isArray()) {
            node.forEach(element -> out.addAll(fields(element, path + "[].")));
        }
        return out;
    }

    // ---------------------------------------------------------------- Seat

    /** A show of its own, two seats held by a customer, and the booking id the replay reserves for. */
    private static final class Held {
        final String show = "contract-" + UUID.randomUUID();
        final String user = STACK.customerToken("customer1");
        final String bookingId = UUID.randomUUID().toString();
        Stack.Hold hold;

        Held() {
            STACK.seedShow(show, 20);
            hold = STACK.hold(user, show, List.of("A1", "A2"));
        }

        ObjectNode reserveBody(Fixture fixture) {
            ObjectNode body = fixture.body();
            body.put("bookingId", bookingId).put("showId", show).put("holdId", hold.holdId())
                    .put("userId", Stack.subject(user))
                    .put("deadline", Instant.now().plus(Duration.ofMinutes(10)).toString());
            body.putObject("fencing").put("generation", hold.generation()).put("counter", hold.counter());
            return body;
        }

        Stack.Response reserve(Object body) {
            return STACK.http("POST", STACK.seatUrl() + "/internal/v1/reservations", STACK.bookingClientToken(), body);
        }

        /** Reserves and returns the {@code ownershipVersions} object. */
        Map<String, Long> reserved(Fixture fixture) {
            Stack.Response response = reserve(standardBody());
            assertThat(response.status()).as("arrange reserve: %s", response).isEqualTo(200);
            Map<String, Long> versions = new LinkedHashMap<>();
            response.body().path("seats").forEach(s -> versions.put(s.path("seatId").asText(),
                    s.path("ownershipVersion").asLong()));
            return versions;
        }

        private Map<String, Object> standardBody() {
            return Map.of("bookingId", bookingId, "showId", show, "holdId", hold.holdId(),
                    "userId", Stack.subject(user), "showVersion", 1,
                    "fencing", Map.of("generation", hold.generation(), "counter", hold.counter()),
                    "deadline", Instant.now().plus(Duration.ofMinutes(10)).toString());
        }

        Stack.Response confirm(Map<String, Long> versions) {
            return STACK.http("POST", STACK.seatUrl() + "/internal/v1/reservations/" + bookingId + "/confirm",
                    STACK.bookingClientToken(), Map.of("ownershipVersions", versions));
        }

        Stack.Response release(Map<String, Long> versions, String reason) {
            return STACK.http("DELETE", STACK.seatUrl() + "/internal/v1/reservations/" + bookingId,
                    STACK.bookingClientToken(), Map.of("ownershipVersions", versions, "reason", reason));
        }
    }

    private static void seat(Map<String, Replay> replays) {
        replays.put("seat/reserve-ok", f -> {
            Held held = new Held();
            return held.reserve(held.reserveBody(f));
        });
        replays.put("seat/reserve-booking-conflict", f -> {
            Held held = new Held();
            held.reserved(f);
            held.hold = STACK.hold(STACK.customerToken("customer2"), held.show, List.of("A3"));
            ObjectNode body = held.reserveBody(f);
            body.put("userId", Stack.subject(STACK.customerToken("customer2")));
            return held.reserve(body);
        });
        replays.put("seat/reserve-db-unavailable", f -> {
            Held held = new Held();
            STACK.sql("REVOKE SELECT ON seat.seat_booking FROM seat_app");
            try {
                return held.reserve(held.reserveBody(f));
            } finally {
                STACK.sql("GRANT SELECT ON seat.seat_booking TO seat_app");
            }
        });
        replays.put("seat/reserve-expired", f -> {
            Held held = new Held();
            held.reserved(f);
            // the flag keeps the sweeper off the overdue rows until the replay has been answered
            STACK.sql("INSERT INTO seat.booking_hold_flag (booking_id, payment_unknown) VALUES (?, true)",
                    held.bookingId);
            STACK.sql("UPDATE seat.seat_booking SET reserved_until = now() - interval '1 second' WHERE booking_id = ?",
                    held.bookingId);
            return held.reserve(held.reserveBody(f));
        });
        replays.put("seat/reserve-generation-recovering", f -> {
            Held held = new Held();
            STACK.compose("stop", "redis");
            try {
                Stack.Response[] last = new Stack.Response[1];
                Stack.waitFor(Duration.ofSeconds(30), () -> "GENERATION_RECOVERING, last: " + last[0], () -> {
                    last[0] = held.reserve(held.reserveBody(f));
                    return "GENERATION_RECOVERING".equals(last[0].text("code"));
                });
                return last[0];
            } finally {
                STACK.compose("start", "redis");
                STACK.awaitReady("SEAT_HOST_PORT", "/readyz");
                Stack.waitFor(Duration.ofSeconds(60), "holds to work again", () -> STACK.holdResponse(
                        STACK.customerToken("customer2"), held.show, List.of("A9")).status() != 503);
            }
        });
        replays.put("seat/reserve-hold-invalid", f -> {
            Held held = new Held();
            ObjectNode body = held.reserveBody(f);
            body.put("holdId", UUID.randomUUID().toString());
            return held.reserve(body);
        });
        replays.put("seat/reserve-in-progress", f -> {
            Held held = new Held();
            ObjectNode body = held.reserveBody(f);
            CompletableFuture<Stack.Response> first;
            Stack.Response second;
            try (Connection lock = STACK.db()) {
                lock(lock, "SELECT 1 FROM seat.show_state WHERE show_id = '" + held.show + "' FOR UPDATE");
                first = CompletableFuture.supplyAsync(() -> held.reserve(body));
                Stack.pause(Duration.ofMillis(800));
                second = held.reserve(body);
                lock.rollback();
            }
            assertThat(first.join().status()).as("the first attempt").isEqualTo(200);
            return second;
        });
        replays.put("seat/reserve-not-bookable", f -> {
            Held held = new Held();
            STACK.sql("UPDATE seat.show_state SET status = 'CLOSED' WHERE show_id = ?", held.show);
            return held.reserve(held.reserveBody(f));
        });
        replays.put("seat/reserve-seat-conflict", f -> {
            Held held = new Held();
            STACK.sql("INSERT INTO seat.seat_booking (show_id, seat_id, booking_id, ownership_version, status, "
                    + "reserved_until) VALUES (?, 'A1', ?, nextval('seat.ownership_seq'), 'PENDING_PAYMENT', "
                    + "now() + interval '1 minute')", held.show, UUID.randomUUID().toString());
            return held.reserve(held.reserveBody(f));
        });
        replays.put("seat/reserve-show-not-found", f -> {
            Held held = new Held();
            STACK.sql("DELETE FROM seat.show_layout WHERE show_id = ?", held.show);
            STACK.sql("DELETE FROM seat.show_state WHERE show_id = ?", held.show);
            return held.reserve(held.reserveBody(f));
        });
        replays.put("seat/reserve-version-mismatch", f -> {
            Held held = new Held();
            ObjectNode body = held.reserveBody(f);
            body.put("showVersion", 2);
            return held.reserve(body);
        });
        replays.put("seat/confirm-ok", f -> {
            Held held = new Held();
            return held.confirm(held.reserved(f));
        });
        replays.put("seat/confirm-already", f -> {
            Held held = new Held();
            Map<String, Long> versions = held.reserved(f);
            assertThat(held.confirm(versions).status()).isEqualTo(200);
            return held.confirm(versions);
        });
        replays.put("seat/confirm-lost", f -> {
            Held held = new Held();
            return held.confirm(Map.of("A1", 101L, "A2", 102L));
        });
        replays.put("seat/release-ok", f -> {
            Held held = new Held();
            return held.release(held.reserved(f), "CANCELLED");
        });
        replays.put("seat/release-already", f -> {
            Held held = new Held();
            Map<String, Long> versions = held.reserved(f);
            assertThat(held.release(versions, "CANCELLED").status()).isEqualTo(200);
            return held.release(versions, "CANCELLED");
        });
        replays.put("seat/release-confirmed", f -> {
            Held held = new Held();
            Map<String, Long> versions = held.reserved(f);
            assertThat(held.confirm(versions).status()).isEqualTo(200);
            return held.release(versions, "PAYMENT_FAILED");
        });
        replays.put("seat/release-stale", f -> {
            Held held = new Held();
            held.reserved(f);
            return held.release(Map.of("A1", 1L, "A2", 2L), "CANCELLED");
        });
    }

    // ---------------------------------------------------------------- provider

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private static Map<String, String> key(String key) {
        return Map.of("Idempotency-Key", key);
    }

    private static Map<String, Object> charge(String reference, long amount, String cardToken) {
        return Map.of("reference", reference, "amountMinor", amount, "currency", "INR",
                "method", Map.of("type", "CARD", "cardToken", cardToken),
                "captureBy", Instant.now().plus(Duration.ofMinutes(10)).toString(),
                "metadata", Map.of("bookingId", reference, "correlationId", "contract-" + reference,
                        "causationId", "contract", "traceId", "contract"));
    }

    /** POST /v1/payments of 45000 with the given test card. */
    private static Stack.Response create(String reference, String card) {
        return STACK.provider("POST", "/v1/payments", charge(reference, 45_000, STACK.tokenize(card)),
                key("booking:" + reference + ":charge"));
    }

    private static String succeeded(String reference) {
        Stack.Response response = create(reference, Stack.CARD_OK);
        assertThat(response.text("status")).as("arrange a payment: %s", response).isEqualTo("succeeded");
        return response.text("paymentId");
    }

    private static Map<String, Object> refundBody(String reference, long amount) {
        return Map.of("reference", "refund:" + reference, "amountMinor", amount,
                "metadata", Map.of("bookingId", reference, "correlationId", "contract-" + reference,
                        "causationId", "contract", "traceId", "contract"));
    }

    private static Stack.Response refund(String paymentId, String reference, long amount) {
        return STACK.provider("POST", "/v1/payments/" + paymentId + "/refunds", refundBody(reference, amount),
                key("refund:" + reference));
    }

    private interface Call {
        Stack.Response run();
    }

    /** With the card network down, the provider cannot know the outcome of its card step. */
    private static Stack.Response withoutCardNetwork(Call call) {
        STACK.compose("stop", "gateway-simulator");
        try {
            return call.run();
        } finally {
            // --wait: until the container's healthcheck passes; its published port serves only tokenization
            STACK.compose("up", "-d", "--no-deps", "--no-recreate", "--wait", "gateway-simulator");
        }
    }

    /** The request body of the fixture with this replay's reference, a fresh token and a live deadline. */
    private static ObjectNode createBody(Fixture f, String reference, String cardToken) {
        ObjectNode body = f.body();
        body.put("reference", reference);
        if (cardToken != null) {
            ((ObjectNode) body.path("method")).put("cardToken", cardToken);
        }
        if ("<any>".equals(body.path("captureBy").asText())) {
            body.put("captureBy", Instant.now().plus(Duration.ofMinutes(10)).toString());
        }
        ((ObjectNode) body.path("metadata")).put("bookingId", reference).put("correlationId", "contract-" + reference)
                .put("causationId", "contract").put("traceId", "contract");
        return body;
    }

    private static Stack.Response postCreate(Fixture f, String reference, String cardToken, String idempotencyKey) {
        return STACK.provider("POST", "/v1/payments", createBody(f, reference, cardToken), key(idempotencyKey));
    }

    /** A refund the card network refused: status FAILED. */
    private static String[] failedRefund() {
        String reference = uuid();
        Stack.Response paid = create(reference, Stack.CARD_REFUND_DECLINE);
        assertThat(paid.text("status")).as("arrange: %s", paid).isEqualTo("succeeded");
        Stack.Response refund = refund(paid.text("paymentId"), reference, 33_750);
        String id = refund.text("refundId");
        Stack.waitFor(Duration.ofSeconds(60), "the refund to fail", () -> "failed".equals(
                STACK.provider("GET", "/v1/refunds/" + id, null, Map.of()).text("status")));
        return new String[] {id, reference};
    }

    private static String[] succeededRefund() {
        String reference = uuid();
        Stack.Response refund = refund(succeeded(reference), reference, 33_750);
        assertThat(refund.text("status")).as("arrange a refund: %s", refund).isEqualTo("succeeded");
        return new String[] {refund.text("refundId"), reference};
    }

    private static void provider(Map<String, Replay> replays) {
        replays.put("provider/by-reference-not-found", f -> STACK.provider("GET",
                "/v1/payments/by-reference/" + uuid(), null, Map.of()));
        replays.put("provider/create-bad-key", f -> {
            String reference = uuid();
            return STACK.http("POST", STACK.providerUrl() + "/v1/payments", "invalid",
                    createBody(f, reference, null), key("booking:" + reference + ":charge"));
        });
        replays.put("provider/create-capture-deadline-passed", f -> {
            String reference = uuid();
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_OK), "booking:" + reference + ":charge");
        });
        replays.put("provider/create-failed", f -> {
            String reference = uuid();
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_DECLINE), "booking:" + reference + ":charge");
        });
        replays.put("provider/create-idempotency-conflict", f -> {
            String reference = uuid();
            succeeded(reference);
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_OK), "booking:" + reference + ":charge");
        });
        replays.put("provider/create-invalid-token", f -> {
            String reference = uuid();
            return postCreate(f, reference, null, "booking:" + reference + ":charge");
        });
        replays.put("provider/create-processing", f -> {
            String reference = uuid();
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_CAPTURE_TIMEOUT_NOT_APPLIED),
                    "booking:" + reference + ":charge");
        });
        replays.put("provider/create-reference-already-used", f -> {
            String reference = uuid();
            succeeded(reference);
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_OK), "contract-other-" + reference);
        });
        replays.put("provider/create-reference-tombstoned", f -> {
            String reference = uuid();
            STACK.provider("POST", "/v1/payments/by-reference/" + reference + "/resolve", null,
                    key("resolve:" + reference));
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_OK), "booking:" + reference + ":charge");
        });
        replays.put("provider/create-replay", f -> {
            String reference = uuid();
            succeeded(reference);
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_OK), "booking:" + reference + ":charge");
        });
        replays.put("provider/create-succeeded", f -> {
            String reference = uuid();
            return postCreate(f, reference, STACK.tokenize(Stack.CARD_OK), "booking:" + reference + ":charge");
        });
        replays.put("provider/refund-by-reference-not-found", f -> STACK.provider("GET",
                "/v1/refunds/by-reference/refund:" + uuid(), null, Map.of()));
        replays.put("provider/refund-create", f -> {
            String reference = uuid();
            String paymentId = succeeded(reference);
            return withoutCardNetwork(() -> refund(paymentId, reference, 33_750));
        });
        replays.put("provider/refund-replay", f -> {
            String reference = uuid();
            String paymentId = succeeded(reference);
            return withoutCardNetwork(() -> {
                assertThat(refund(paymentId, reference, 33_750).status()).isEqualTo(201);
                return refund(paymentId, reference, 33_750);
            });
        });
        replays.put("provider/refund-exceeds", f -> {
            String reference = uuid();
            return refund(succeeded(reference), reference, 45_001);
        });
        replays.put("provider/refund-idempotency-conflict", f -> {
            String reference = uuid();
            String paymentId = succeeded(reference);
            assertThat(refund(paymentId, reference, 33_750).status()).isEqualTo(201);
            return refund(paymentId, reference, 33_751);
        });
        replays.put("provider/refund-not-succeeded", f -> {
            String reference = uuid();
            Stack.Response declined = create(reference, Stack.CARD_DECLINE);
            return refund(declined.text("paymentId"), reference, 33_750);
        });
        replays.put("provider/refund-retry", f -> {
            String id = failedRefund()[0];
            return STACK.provider("POST", "/v1/refunds/" + id + "/retry", null, key("retry:" + id));
        });
        replays.put("provider/refund-status-failed", f -> STACK.provider("GET",
                "/v1/refunds/" + failedRefund()[0], null, Map.of()));
        replays.put("provider/refund-status-attention", f -> {
            String id = failedRefund()[0];
            STACK.ledgerSql("UPDATE provider_refund SET status = 'ESCALATED', failure_code = NULL WHERE refund_id = '"
                    + UUID.fromString(id) + "'");
            return STACK.provider("GET", "/v1/refunds/" + id, null, Map.of());
        });
        replays.put("provider/refund-status-by-id", f -> STACK.provider("GET",
                "/v1/refunds/" + succeededRefund()[0], null, Map.of()));
        replays.put("provider/refund-status-by-reference", f -> STACK.provider("GET",
                "/v1/refunds/by-reference/refund:" + succeededRefund()[1], null, Map.of()));
        replays.put("provider/status-by-id", f -> STACK.provider("GET", "/v1/payments/" + succeeded(uuid()), null,
                Map.of()));
        replays.put("provider/status-by-reference", f -> {
            String reference = uuid();
            succeeded(reference);
            return STACK.provider("GET", "/v1/payments/by-reference/" + reference, null, Map.of());
        });
        replays.put("provider/status-attention", f -> {
            String paymentId = escalatedVoid();
            return STACK.provider("GET", "/v1/payments/" + paymentId, null, Map.of());
        });
        replays.put("provider/retry-void-accepted", f -> {
            String paymentId = escalatedVoid();
            return STACK.provider("POST", "/v1/payments/" + paymentId + "/retry-void", f.body(),
                    key("retry-void:" + paymentId));
        });
        replays.put("provider/retry-void-not-escalated", f -> {
            String paymentId = succeeded(uuid());
            return STACK.provider("POST", "/v1/payments/" + paymentId + "/retry-void", f.body(),
                    key("retry-void:" + paymentId));
        });
        replays.put("provider/resolve-failed", f -> {
            String reference = uuid();
            assertThat(create(reference, Stack.CARD_CAPTURE_TIMEOUT_NOT_APPLIED).text("status"))
                    .isEqualTo("processing");
            return STACK.provider("POST", "/v1/payments/by-reference/" + reference + "/resolve", null,
                    key("resolve:" + reference));
        });
        replays.put("provider/resolve-tombstoned", f -> {
            String reference = uuid();
            return STACK.provider("POST", "/v1/payments/by-reference/" + reference + "/resolve", null,
                    key("resolve:" + reference));
        });
        replays.put("provider/report-integrity", f -> STACK.provider("GET", "/v1/reports/integrity?fresh=true", null,
                Map.of()));
        replays.put("provider/report-transactions", f -> {
            succeeded(uuid());
            succeeded(uuid());
            Stack.pause(Duration.ofSeconds(6)); // postings younger than 5 s are withheld
            return STACK.provider("GET", "/v1/reports/transactions?limit=1", null, Map.of());
        });
        replays.put("provider/webhook-redeliver", f -> {
            succeeded(uuid());
            String event = STACK.ledgerSql("SELECT id FROM webhook_event ORDER BY created_at DESC LIMIT 1");
            return STACK.provider("POST", "/v1/webhook-events/" + event + "/redeliver", null, key("redeliver:" + event));
        });
    }

    /** A payment whose void was given up: through ordinary calls that takes about an hour, so it is set by SQL. */
    private static String escalatedVoid() {
        Stack.Response processing = create(uuid(), Stack.CARD_CAPTURE_TIMEOUT_NOT_APPLIED);
        assertThat(processing.text("status")).as("arrange: %s", processing).isEqualTo("processing");
        String paymentId = processing.text("paymentId");
        STACK.ledgerSql("UPDATE provider_payment SET status = 'VOID_ESCALATED' WHERE payment_id = '"
                + UUID.fromString(paymentId) + "'");
        return paymentId;
    }

    private static void lock(Connection connection, String sql) throws SQLException {
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
