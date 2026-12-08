package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Replays the shared HTTP fixtures SeatFlow's stubs serve, with the state tests/contracts/README.md
 * describes. The fixtures' example ids are replaced by the ones this run produced.
 */
class ProviderContractIT extends ProviderITBase {

    private static final Path FIXTURES = Path.of("../../../tests/contracts/provider");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PAYMENT_ID = "9a000000-0000-4000-8000-000000000001";
    private static final String TRANSACTION_ID = "7e000000-0000-4000-8000-000000000001";
    private static final String REFUND_ID = "5c000000-0000-4000-8000-000000000001";
    private static final String REFUND_TRANSACTION_ID = "7e000000-0000-4000-8000-000000000002";
    private static final String REFUND_REFERENCE = "refund:" + REFERENCE;
    private static final String EVENT_ID = "6f1c2f3a-0000-4000-8000-000000000001";
    private static final String ANY = "<any>";
    private static final String CHARGE_KEY = "booking:" + REFERENCE + ":charge";
    private static final String RUN_ID = "1d000000-0000-4000-8000-000000000001";
    private static final String CREATED_AT = "2026-12-07T10:00:00Z";
    private static final String FINISHED_AT = "2026-12-07T10:05:00Z";

    /** The example ids of one replay and what stands for them. */
    private final Map<String, String> ids = new LinkedHashMap<>();

    private Map<String, Runnable> arrangements() {
        Runnable nothing = () -> {
        };
        Map<String, Runnable> map = new LinkedHashMap<>();
        map.put("create-bad-key", nothing);
        map.put("create-capture-deadline-passed", nothing);
        map.put("create-invalid-token", nothing);
        map.put("create-processing", nothing);
        map.put("create-succeeded", () -> {
            gatewayWorks();
            ids.put(TRANSACTION_ID, ANY);
        });
        map.put("create-failed", () -> GATEWAY.scenario("authorize", Scenario.DECLINE));
        map.put("resolve-failed", () -> {
            GATEWAY.scenario("authorize", Scenario.SUCCESS);
            GATEWAY.scenario("capture", Scenario.ERROR_500_NOT_APPLIED);
            aPayment();
        });
        map.put("create-idempotency-conflict", this::aPayment);
        map.put("create-reference-already-used", this::aPayment);
        map.put("create-replay", this::aSucceededPayment);
        map.put("create-reference-tombstoned",
                () -> assertThat(resolve(REFERENCE, "k").statusCode()).isEqualTo(409));
        map.put("resolve-tombstoned", nothing);
        map.put("by-reference-not-found", nothing);
        map.put("status-by-id", this::aSucceededPayment);
        map.put("status-by-reference", this::aSucceededPayment);
        map.put("status-attention", () -> setStatus(aPayment(), "VOID_ESCALATED"));
        map.put("retry-void-accepted", () -> setStatus(aPayment(), "VOID_ESCALATED"));
        map.put("retry-void-not-escalated", this::aPayment);
        map.put("webhook-redeliver", () -> {
            aSucceededPayment();
            ids.put(EVENT_ID, jdbc.queryForObject("SELECT id::text FROM webhook_event", String.class));
        });
        map.put("refund-create", () -> aCardRefundThatIs(Scenario.ERROR_500_NOT_APPLIED));
        map.put("refund-replay", () -> aRefund(Scenario.ERROR_500_NOT_APPLIED));
        map.put("refund-idempotency-conflict", () -> aRefund(Scenario.ERROR_500_NOT_APPLIED));
        map.put("refund-exceeds", () -> aCardRefundThatIs(Scenario.SUCCESS));
        map.put("refund-not-succeeded", this::aPayment);
        map.put("refund-by-reference-not-found", nothing);
        map.put("refund-retry", () -> aRefund(Scenario.DECLINE));
        map.put("refund-status-failed", () -> aRefund(Scenario.DECLINE));
        map.put("refund-status-attention", () -> jdbc.update(
                "UPDATE provider_refund SET status = 'ESCALATED' WHERE refund_id = ?",
                aRefund(Scenario.ERROR_500_NOT_APPLIED)));
        map.put("refund-status-by-id", () -> aRefund(Scenario.SUCCESS));
        map.put("refund-status-by-reference", () -> aRefund(Scenario.SUCCESS));
        map.put("report-transactions", this::twoOldPostings);
        map.put("report-integrity", () -> {
            ids.put(RUN_ID, ANY);
            ids.put(FINISHED_AT, ANY);
        });
        return map;
    }

    /** A succeeded payment with a real card charge, and what a card refund of it will meet. */
    private UUID aCardRefundThatIs(Scenario scenario) {
        UUID payment = succeededPayment(REFERENCE);
        GATEWAY.scenario("refund", scenario);
        ids.put(PAYMENT_ID, payment.toString());
        return payment;
    }

    private UUID aRefund(Scenario scenario) {
        UUID refund = newRefund(aCardRefundThatIs(scenario), REFUND_REFERENCE, 33750);
        ids.put(REFUND_ID, refund.toString());
        if (scenario == Scenario.SUCCESS) {
            ids.put(REFUND_TRANSACTION_ID, refundColumn(refund, "ledger_transaction_id"));
        }
        return refund;
    }

    private UUID aPayment() {
        HttpResponse<String> created = create(CHARGE_KEY, createBody(REFERENCE, 45000));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        UUID id = UUID.fromString(field(created, "paymentId"));
        ids.put(PAYMENT_ID, id.toString());
        return id;
    }

    private void aSucceededPayment() {
        UUID id = aPayment();
        setStatus(id, "CAPTURED");
        assertThat(posting.post(id)).isEqualTo(PaymentPostingService.PostOutcome.POSTED);
        ids.put(TRANSACTION_ID, jdbc.queryForObject(
                "SELECT ledger_transaction_id::text FROM provider_payment WHERE payment_id = ?", String.class, id));
    }

    /** Two charges past the five seconds in which a posting is withheld: one page of one, and more. */
    private void twoOldPostings() {
        aSucceededPayment();
        succeededPayment("second");
        jdbc.update("UPDATE transactions SET created_at = created_at - interval '1 minute'");
        String transaction = ids.get(TRANSACTION_ID);
        String createdAt = jdbc.queryForObject("SELECT created_at FROM transactions WHERE id = ?::uuid",
                OffsetDateTime.class, transaction).toInstant().toString();
        ids.put(cursor(CREATED_AT, TRANSACTION_ID), cursor(createdAt, transaction));
        ids.put(CREATED_AT, createdAt);
    }

    private static String cursor(String createdAt, String transactionId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((createdAt + "|" + transactionId).getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> fixtureNames() {
        try (Stream<Path> files = Files.list(FIXTURES)) {
            return files.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".json"))
                    .map(n -> n.substring(0, n.length() - ".json".length()))
                    // not an HTTP exchange: WebhookSignerTest reads it
                    .filter(n -> !n.equals("webhook-signature")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void everyFixtureIsReplayed() {
        assertThat(fixtureNames()).containsExactlyInAnyOrderElementsOf(arrangements().keySet());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtureNames")
    void answersAsTheFixtureSays(String name) {
        JsonNode fixture = JSON.readTree(FIXTURES.resolve(name + ".json").toFile());
        assertThat(arrangements()).as("no arrangement for %s", name).containsKey(name);
        ids.clear();
        arrangements().get(name).run();

        JsonNode request = fixture.get("request");
        Map<String, String> headers = new LinkedHashMap<>();
        request.get("headers").properties().forEach(header -> {
            String value = header.getValue().asString();
            if (value.equals(ANY)) {
                value = header.getKey().equals("Authorization") ? "Bearer " + API_KEY : "contract-" + UUID.randomUUID();
            }
            headers.put(header.getKey(), value);
        });
        JsonNode body = request.get("body");
        if (body.isObject()) {
            fill((ObjectNode) body);
        }

        HttpResponse<String> response = send(request.get("method").asString(),
                substitute(request.get("path").asString()), headers,
                body.isNull() ? null : JSON.writeValueAsString(body));

        JsonNode expected = fixture.get("response");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected.get("status").asInt());
        expected.get("headers").properties().forEach(header ->
                assertThat(response.headers().firstValue(header.getKey())).as(header.getKey())
                        .contains(header.getValue().asString()));
        // Only a replay says so.
        assertThat(response.headers().firstValue("X-Idempotent-Replay").isPresent())
                .isEqualTo(expected.get("headers").has("X-Idempotent-Replay"));
        if (expected.get("body").isNull()) {
            assertThat(response.body()).isEmpty();
        } else {
            assertMatches("body", expected.get("body"), JSON.readTree(response.body()));
        }
    }

    /** Request placeholders: a deadline ahead, and any text elsewhere. */
    private static void fill(ObjectNode node) {
        List.copyOf(node.propertyNames()).forEach(name -> {
            JsonNode value = node.get(name);
            if (value.isObject()) {
                fill((ObjectNode) value);
            } else if (value.isString() && value.asString().equals(ANY)) {
                node.put(name, name.equals("captureBy") ? Instant.now().plusSeconds(3600).toString() : "contract");
            }
        });
    }

    private String substitute(String text) {
        for (Map.Entry<String, String> id : ids.entrySet()) {
            text = text.replace(id.getKey(), id.getValue());
        }
        return text;
    }

    private void assertMatches(String at, JsonNode expected, JsonNode actual) {
        if (expected.isString() && expected.asString().equals(ANY)) {
            return;
        }
        if (expected.isObject()) {
            assertThat(actual.isObject()).as(at).isTrue();
            assertThat(actual.propertyNames()).as(at).containsExactlyInAnyOrderElementsOf(expected.propertyNames());
            expected.properties().forEach(
                    f -> assertMatches(at + "." + f.getKey(), f.getValue(), actual.get(f.getKey())));
        } else if (expected.isArray()) {
            assertThat(actual.isArray()).as(at).isTrue();
            assertThat(actual.size()).as(at).isEqualTo(expected.size());
            for (int i = 0; i < expected.size(); i++) {
                assertMatches(at + "[" + i + "]", expected.get(i), actual.get(i));
            }
        } else if (expected.isString()) {
            String value = substitute(expected.asString());
            // A payment or posting the request itself creates has an id nobody knew beforehand.
            if (!value.equals(PAYMENT_ID) && !value.equals(REFUND_ID) && !value.equals(ANY)) {
                assertThat(actual.asString()).as(at).isEqualTo(value);
            }
        } else {
            assertThat(actual).as(at).isEqualTo(expected);
        }
    }
}
