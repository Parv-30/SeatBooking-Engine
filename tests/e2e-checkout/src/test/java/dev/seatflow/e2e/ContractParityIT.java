package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Replays every fixture of {@code tests/contracts/{seat,provider}} against the real Seat and Ledger provider and
 * compares the status, the listed headers, {@code code} and the field names (D8). The request sent is the fixture's
 * own (method, path, headers and body); only its example ids, its {@code "<any>"} values and Seat's ownership
 * versions are replaced with the ones obtained here. State that ordinary calls cannot produce is arranged with SQL as
 * {@code tests/contracts/README.md} describes. A fixture that is neither replayed nor listed in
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

    /** One replay: arranges the state, sends the fixture's request and returns the answer. */
    private interface Replay {
        Stack.Response run(Fixture fixture) throws Exception;
    }

    private record Fixture(String name, JsonNode request, JsonNode response) {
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
            Fixture fixture = fixture(e.getKey());
            compare(fixture, e.getValue().run(fixture));
        }));
    }

    private static Fixture fixture(String name) {
        try {
            JsonNode json = Stack.JSON.readTree(STACK.root.resolve("tests/contracts/" + name + ".json").toFile());
            return new Fixture(name, json.path("request"), json.path("response"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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

    // ---------------------------------------------------------------- the fixture's request

    /** The example ids the fixtures use; a replay maps them to the ones it obtained. */
    private static final String BOOKING = "b0000000-0000-4000-8000-000000000001";
    private static final String PAYMENT = "9a000000-0000-4000-8000-000000000001";
    private static final String REFUND = "5c000000-0000-4000-8000-000000000001";
    private static final String EVENT = "6f1c2f3a-0000-4000-8000-000000000001";
    private static final String SHOW = "show-contract-1";
    private static final String CARD_TOKEN = "tok_0123456789abcdef";

    private record Prepared(String method, String url, Map<String, String> headers, JsonNode body) {
        Stack.Response send() {
            return STACK.http(method, url, null, body, headers);
        }
    }

    /**
     * The fixture's request with {@code ids} (example to real) substituted in its path, headers and body strings, and
     * every {@code "<any>"} body field filled from {@code any} by field name. A value left unfilled fails the replay.
     * {@code "<any>"} credentials become the caller of that API, {@code "<any>"} idempotency keys a new one.
     */
    private static Prepared prepare(Fixture f, Map<String, String> ids, Map<String, Object> any) {
        boolean seat = f.name().startsWith("seat/");
        Map<String, String> headers = new LinkedHashMap<>();
        f.request().path("headers").properties().forEach(h -> {
            String value = h.getValue().asText();
            if ("<any>".equals(value)) {
                value = switch (h.getKey()) {
                    case "Authorization" -> "Bearer "
                            + (seat ? STACK.bookingClientToken() : STACK.env("PROVIDER_API_KEY"));
                    case "Idempotency-Key" -> uuid();
                    default -> throw new AssertionError("no value for header " + h.getKey() + " of " + f.name());
                };
            }
            headers.put(h.getKey(), substitute(value, ids));
        });
        JsonNode body = f.request().path("body");
        return new Prepared(f.request().path("method").asText(),
                (seat ? STACK.seatUrl() : STACK.providerUrl()) + substitute(f.request().path("path").asText(), ids),
                headers, body.isNull() || body.isMissingNode() ? null : fill(f, body, "", ids, any));
    }

    /** A provider fixture's request. */
    private static Stack.Response send(Fixture f, Map<String, String> ids) {
        return prepare(f, ids, anyValues(ids)).send();
    }

    /** The {@code "<any>"} fields every provider request shares. */
    private static Map<String, Object> anyValues(Map<String, String> ids) {
        return Map.of("captureBy", Instant.now().plus(Duration.ofMinutes(10)).toString(),
                "correlationId", "contract-" + ids.getOrDefault(BOOKING, "replay"),
                "causationId", "contract", "traceId", "contract");
    }

    private static String substitute(String value, Map<String, String> ids) {
        for (Map.Entry<String, String> id : ids.entrySet()) {
            value = value.replace(id.getKey(), id.getValue());
        }
        return value;
    }

    private static JsonNode fill(Fixture f, JsonNode node, String name, Map<String, String> ids,
            Map<String, Object> any) {
        if (node.isObject()) {
            ObjectNode out = Stack.JSON.createObjectNode();
            node.properties().forEach(e -> out.set(e.getKey(), fill(f, e.getValue(), e.getKey(), ids, any)));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = Stack.JSON.createArrayNode();
            node.forEach(element -> out.add(fill(f, element, name, ids, any)));
            return out;
        }
        if (!node.isTextual()) {
            return node;
        }
        if ("<any>".equals(node.asText())) {
            assertThat(any).as("a value for %s of %s", name, f.name()).containsKey(name);
            return Stack.JSON.valueToTree(any.get(name));
        }
        return Stack.JSON.valueToTree(substitute(node.asText(), ids));
    }

    // ---------------------------------------------------------------- Seat

    /** A show of its own, two seats held by a customer, and the booking id the replay reserves for. */
    private static final class Held {
        final String show = "contract-" + UUID.randomUUID();
        final String user = STACK.customerToken("customer1");
        final String bookingId = UUID.randomUUID().toString();
        final Map<String, String> ids = Map.of(BOOKING, bookingId, SHOW, show);
        final Stack.Hold hold;

        Held() {
            STACK.seedShow(show, 20);
            hold = STACK.hold(user, show, List.of("A1", "A2"));
        }

        /** What the reserve fixtures leave open: the caller, their hold and a live deadline. */
        Map<String, Object> holdValues() {
            return new LinkedHashMap<>(Map.of("holdId", hold.holdId(), "userId", Stack.subject(user),
                    "generation", hold.generation(), "counter", hold.counter(),
                    "deadline", Instant.now().plus(Duration.ofMinutes(10)).toString()));
        }

        Stack.Response reserve(Fixture reserveFixture) {
            return prepare(reserveFixture, ids, holdValues()).send();
        }

        /** Arranges a reservation with the reserve-ok fixture; returns its {@code ownershipVersions}. */
        Map<String, Long> reserved() {
            Stack.Response response = reserve(fixture("seat/reserve-ok"));
            assertThat(response.status()).as("arrange reserve: %s", response).isEqualTo(200);
            Map<String, Long> versions = new LinkedHashMap<>();
            response.body().path("seats").forEach(s -> versions.put(s.path("seatId").asText(),
                    s.path("ownershipVersion").asLong()));
            return versions;
        }

        /** The fixture's confirm or release, with its example versions replaced by the obtained ones. */
        Stack.Response withVersions(Fixture f, Map<String, Long> versions) {
            Prepared request = prepare(f, ids, Map.of());
            ObjectNode named = (ObjectNode) request.body().path("ownershipVersions");
            Set<String> seats = new HashSet<>();
            named.properties().forEach(seat -> seats.add(seat.getKey()));
            assertThat(seats).as("seats of %s", f.name()).isEqualTo(versions.keySet());
            versions.forEach(named::put);
            return request.send();
        }

        /** The fixture's confirm or release as written: for the answers to versions Seat never issued. */
        Stack.Response asWritten(Fixture f) {
            return prepare(f, ids, Map.of()).send();
        }
    }

    private static void seat(Map<String, Replay> replays) {
        replays.put("seat/reserve-ok", f -> new Held().reserve(f));
        replays.put("seat/reserve-booking-conflict", f -> {
            Held held = new Held();
            held.reserved();
            String other = STACK.customerToken("customer2");
            Stack.Hold second = STACK.hold(other, held.show, List.of("A3"));
            Map<String, Object> values = held.holdValues();
            values.put("holdId", second.holdId());
            values.put("counter", second.counter());
            values.put("userId", Stack.subject(other));
            return prepare(f, held.ids, values).send();
        });
        replays.put("seat/reserve-db-unavailable", f -> {
            Held held = new Held();
            STACK.sql("REVOKE SELECT ON seat.seat_booking FROM seat_app");
            try {
                return held.reserve(f);
            } finally {
                STACK.sql("GRANT SELECT ON seat.seat_booking TO seat_app");
            }
        });
        replays.put("seat/reserve-expired", f -> {
            Held held = new Held();
            held.reserved();
            // the flag keeps the sweeper off the overdue rows until the replay has been answered
            STACK.sql("INSERT INTO seat.booking_hold_flag (booking_id, payment_unknown) VALUES (?, true)",
                    held.bookingId);
            STACK.sql("UPDATE seat.seat_booking SET reserved_until = now() - interval '1 second' WHERE booking_id = ?",
                    held.bookingId);
            return held.reserve(f);
        });
        replays.put("seat/reserve-generation-recovering", f -> {
            Held held = new Held();
            STACK.compose("stop", "redis");
            try {
                Stack.Response[] last = new Stack.Response[1];
                Stack.waitFor(Duration.ofSeconds(30), () -> "GENERATION_RECOVERING, last: " + last[0], () -> {
                    last[0] = held.reserve(f);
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
            Map<String, Object> values = held.holdValues();
            values.put("holdId", uuid()); // no such hold
            return prepare(f, held.ids, values).send();
        });
        replays.put("seat/reserve-in-progress", f -> {
            Held held = new Held();
            Prepared request = prepare(f, held.ids, held.holdValues());
            CompletableFuture<Stack.Response> first;
            Stack.Response second;
            try (Connection lock = STACK.db()) {
                lock(lock, "SELECT 1 FROM seat.show_state WHERE show_id = '" + held.show + "' FOR UPDATE");
                first = CompletableFuture.supplyAsync(request::send);
                Stack.pause(Duration.ofMillis(800));
                second = request.send();
                lock.rollback();
            }
            assertThat(first.join().status()).as("the first attempt").isEqualTo(200);
            return second;
        });
        replays.put("seat/reserve-not-bookable", f -> {
            Held held = new Held();
            STACK.sql("UPDATE seat.show_state SET status = 'CLOSED' WHERE show_id = ?", held.show);
            return held.reserve(f);
        });
        replays.put("seat/reserve-seat-conflict", f -> {
            Held held = new Held();
            STACK.sql("INSERT INTO seat.seat_booking (show_id, seat_id, booking_id, ownership_version, status, "
                    + "reserved_until) VALUES (?, 'A1', ?, nextval('seat.ownership_seq'), 'PENDING_PAYMENT', "
                    + "now() + interval '1 minute')", held.show, uuid());
            return held.reserve(f);
        });
        replays.put("seat/reserve-show-not-found", f -> {
            Held held = new Held();
            STACK.sql("DELETE FROM seat.show_layout WHERE show_id = ?", held.show);
            STACK.sql("DELETE FROM seat.show_state WHERE show_id = ?", held.show);
            return held.reserve(f);
        });
        replays.put("seat/reserve-version-mismatch", f -> {
            Held held = new Held();
            // the show has moved on since the hold was taken
            STACK.sql("UPDATE seat.show_state SET show_version = 2 WHERE show_id = ?", held.show);
            return held.reserve(f);
        });
        replays.put("seat/confirm-ok", f -> {
            Held held = new Held();
            return held.withVersions(f, held.reserved());
        });
        replays.put("seat/confirm-already", f -> {
            Held held = new Held();
            Map<String, Long> versions = held.reserved();
            assertThat(held.withVersions(f, versions).status()).isEqualTo(200);
            return held.withVersions(f, versions);
        });
        replays.put("seat/confirm-lost", f -> new Held().asWritten(f));
        replays.put("seat/release-ok", f -> {
            Held held = new Held();
            return held.withVersions(f, held.reserved());
        });
        replays.put("seat/release-already", f -> {
            Held held = new Held();
            Map<String, Long> versions = held.reserved();
            assertThat(held.withVersions(f, versions).status()).isEqualTo(200);
            return held.withVersions(f, versions);
        });
        replays.put("seat/release-confirmed", f -> {
            Held held = new Held();
            Map<String, Long> versions = held.reserved();
            assertThat(held.withVersions(fixture("seat/confirm-ok"), versions).status()).isEqualTo(200);
            return held.withVersions(f, versions);
        });
        replays.put("seat/release-stale", f -> {
            Held held = new Held();
            // the fixture's versions 1 and 2 must not be the ones of this reservation
            assertThat(held.reserved().values()).doesNotContain(1L, 2L);
            return held.asWritten(f);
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

    /** Arranges a payment of 45000 with the given test card. */
    private static Stack.Response create(String reference, String card) {
        return STACK.provider("POST", "/v1/payments", charge(reference, 45_000, STACK.tokenize(card)),
                key("booking:" + reference + ":charge"));
    }

    private static String succeeded(String reference) {
        Stack.Response response = create(reference, Stack.CARD_OK);
        assertThat(response.text("status")).as("arrange a payment: %s", response).isEqualTo("succeeded");
        return response.text("paymentId");
    }

    /** Arranges a refund of 33750 under the reference and key the refund fixtures use. */
    private static Stack.Response refund(String paymentId, String reference) {
        return STACK.provider("POST", "/v1/payments/" + paymentId + "/refunds",
                Map.of("reference", "refund:" + reference, "amountMinor", 33_750,
                        "metadata", Map.of("bookingId", reference, "correlationId", "contract-" + reference,
                                "causationId", "contract", "traceId", "contract")),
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
            // Healthy is the simulator's own view. The provider's JVM can still hold the failed lookup of the
            // stopped container's name (10 s), and every card step until then is left "processing".
            Stack.waitFor(Duration.ofSeconds(60), "the provider to reach the card network again",
                    () -> "succeeded".equals(create(uuid(), Stack.CARD_OK).text("status")));
        }
    }

    /** A new booking id and a new card token in place of a create fixture's. */
    private static Map<String, String> createIds(String reference, String card) {
        return Map.of(BOOKING, reference, CARD_TOKEN, STACK.tokenize(card));
    }

    /** A refund the card network refused: status FAILED. */
    private static String failedRefund() {
        String reference = uuid();
        Stack.Response paid = create(reference, Stack.CARD_REFUND_DECLINE);
        assertThat(paid.text("status")).as("arrange: %s", paid).isEqualTo("succeeded");
        String id = refund(paid.text("paymentId"), reference).text("refundId");
        Stack.waitFor(Duration.ofSeconds(60), "the refund to fail", () -> "failed".equals(
                STACK.provider("GET", "/v1/refunds/" + id, null, Map.of()).text("status")));
        return id;
    }

    private static String[] succeededRefund() {
        String reference = uuid();
        Stack.Response refund = refund(succeeded(reference), reference);
        assertThat(refund.text("status")).as("arrange a refund: %s", refund).isEqualTo("succeeded");
        return new String[] {refund.text("refundId"), reference};
    }

    /** The fixture's refund request against a payment made with {@code card}. */
    private static Stack.Response refundFixture(Fixture f, String card) {
        String reference = uuid();
        Stack.Response paid = create(reference, card);
        assertThat(paid.status()).as("arrange: %s", paid).isEqualTo(201);
        return send(f, Map.of(BOOKING, reference, PAYMENT, paid.text("paymentId")));
    }

    private static Prepared refundRequest(Fixture f) {
        String reference = uuid();
        Map<String, String> ids = Map.of(BOOKING, reference, PAYMENT, succeeded(reference));
        return prepare(f, ids, anyValues(ids));
    }

    private static void provider(Map<String, Replay> replays) {
        replays.put("provider/by-reference-not-found", f -> send(f, Map.of(BOOKING, uuid())));
        replays.put("provider/create-bad-key", f -> send(f, Map.of(BOOKING, uuid())));
        replays.put("provider/create-capture-deadline-passed", f -> send(f, createIds(uuid(), Stack.CARD_OK)));
        replays.put("provider/create-failed", f -> send(f, createIds(uuid(), Stack.CARD_DECLINE)));
        replays.put("provider/create-idempotency-conflict", f -> {
            String reference = uuid();
            succeeded(reference);
            return send(f, createIds(reference, Stack.CARD_OK));
        });
        replays.put("provider/create-invalid-token", f -> send(f, Map.of(BOOKING, uuid())));
        replays.put("provider/create-processing",
                f -> send(f, createIds(uuid(), Stack.CARD_CAPTURE_TIMEOUT_NOT_APPLIED)));
        replays.put("provider/create-reference-already-used", f -> {
            String reference = uuid();
            succeeded(reference);
            Map<String, String> ids = new LinkedHashMap<>(createIds(reference, Stack.CARD_OK));
            ids.put("contract-other-key", "contract-other-" + reference);
            return send(f, ids);
        });
        replays.put("provider/create-reference-tombstoned", f -> {
            String reference = uuid();
            STACK.provider("POST", "/v1/payments/by-reference/" + reference + "/resolve", null,
                    key("resolve:" + reference));
            return send(f, createIds(reference, Stack.CARD_OK));
        });
        replays.put("provider/create-replay", f -> {
            String reference = uuid();
            succeeded(reference);
            return send(f, createIds(reference, Stack.CARD_OK));
        });
        replays.put("provider/create-succeeded", f -> send(f, createIds(uuid(), Stack.CARD_OK)));
        replays.put("provider/refund-by-reference-not-found", f -> send(f, Map.of(BOOKING, uuid())));
        replays.put("provider/refund-create", f -> {
            Prepared request = refundRequest(f);
            return withoutCardNetwork(request::send);
        });
        replays.put("provider/refund-replay", f -> {
            Prepared request = refundRequest(f);
            return withoutCardNetwork(() -> {
                assertThat(request.send().status()).isEqualTo(201);
                return request.send();
            });
        });
        replays.put("provider/refund-exceeds", f -> refundFixture(f, Stack.CARD_OK));
        replays.put("provider/refund-idempotency-conflict", f -> {
            String reference = uuid();
            String paymentId = succeeded(reference);
            assertThat(refund(paymentId, reference).status()).isEqualTo(201);
            return send(f, Map.of(BOOKING, reference, PAYMENT, paymentId));
        });
        replays.put("provider/refund-not-succeeded", f -> refundFixture(f, Stack.CARD_DECLINE));
        replays.put("provider/refund-retry", f -> send(f, Map.of(REFUND, failedRefund())));
        replays.put("provider/refund-status-failed", f -> send(f, Map.of(REFUND, failedRefund())));
        replays.put("provider/refund-status-attention", f -> {
            String id = failedRefund();
            STACK.ledgerSql("UPDATE provider_refund SET status = 'ESCALATED', failure_code = NULL WHERE refund_id = '"
                    + UUID.fromString(id) + "'");
            return send(f, Map.of(REFUND, id));
        });
        replays.put("provider/refund-status-by-id", f -> send(f, Map.of(REFUND, succeededRefund()[0])));
        replays.put("provider/refund-status-by-reference", f -> send(f, Map.of(BOOKING, succeededRefund()[1])));
        replays.put("provider/status-by-id", f -> send(f, Map.of(PAYMENT, succeeded(uuid()))));
        replays.put("provider/status-by-reference", f -> {
            String reference = uuid();
            succeeded(reference);
            return send(f, Map.of(BOOKING, reference));
        });
        replays.put("provider/status-attention", f -> send(f, Map.of(PAYMENT, escalatedVoid())));
        replays.put("provider/retry-void-accepted", f -> send(f, Map.of(PAYMENT, escalatedVoid())));
        replays.put("provider/retry-void-not-escalated", f -> send(f, Map.of(PAYMENT, succeeded(uuid()))));
        replays.put("provider/resolve-failed", f -> {
            String reference = uuid();
            assertThat(create(reference, Stack.CARD_CAPTURE_TIMEOUT_NOT_APPLIED).text("status"))
                    .isEqualTo("processing");
            return send(f, Map.of(BOOKING, reference));
        });
        replays.put("provider/resolve-tombstoned", f -> send(f, Map.of(BOOKING, uuid())));
        replays.put("provider/report-integrity", f -> send(f, Map.of()));
        replays.put("provider/report-transactions", f -> {
            succeeded(uuid());
            succeeded(uuid());
            Stack.pause(Duration.ofSeconds(6)); // postings younger than 5 s are withheld
            return send(f, Map.of());
        });
        replays.put("provider/webhook-redeliver", f -> {
            succeeded(uuid());
            String event = STACK.ledgerSql("SELECT id FROM webhook_event ORDER BY created_at DESC LIMIT 1");
            return send(f, Map.of(EVENT, event));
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
