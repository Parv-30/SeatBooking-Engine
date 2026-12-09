package dev.seatflow.payment.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.provider.ProviderAnswer.NoMoney;
import dev.seatflow.payment.provider.ProviderAnswer.NotFound;
import dev.seatflow.payment.provider.ProviderAnswer.Processing;
import dev.seatflow.payment.provider.ProviderAnswer.Succeeded;
import dev.seatflow.payment.provider.ProviderAnswer.Uncertain;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Every provider fixture, as the client classifies it. Only the closed list of RFC 0002 9.2 is a failure. */
class ProviderAnswerTest {

    private static final Path FIXTURES = Path.of("../../tests/contracts/provider");
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Row(String fixture, boolean byReference, Class<? extends ProviderAnswer> expected, String code,
                       boolean alert) {
    }

    static Stream<Row> rows() {
        return Stream.of(
                new Row("create-succeeded", false, Succeeded.class, null, false),
                new Row("create-replay", false, Succeeded.class, null, false),
                new Row("create-processing", false, Processing.class, null, false),
                new Row("create-failed", false, NoMoney.class, "DECLINED", false),
                new Row("create-capture-deadline-passed", false, NoMoney.class, "CAPTURE_DEADLINE_PASSED", false),
                new Row("create-invalid-token", false, NoMoney.class, "INVALID_TOKEN", false),
                new Row("create-reference-tombstoned", false, NoMoney.class, "REFERENCE_TOMBSTONED", false),
                new Row("create-bad-key", false, Uncertain.class, "401:BAD_KEY", true),
                new Row("create-idempotency-conflict", false, Uncertain.class, "409:IDEMPOTENCY_CONFLICT", true),
                new Row("create-reference-already-used", false, Uncertain.class, "409:REFERENCE_ALREADY_USED", true),
                new Row("by-reference-not-found", true, NotFound.class, null, false),
                // the same 404 on a call that is not a by-reference query is not "no payment": it is unknown
                new Row("by-reference-not-found", false, Uncertain.class, "404:NOT_FOUND", true),
                new Row("status-by-reference", true, Succeeded.class, null, false),
                new Row("status-by-id", true, Succeeded.class, null, false),
                new Row("status-attention", true, Processing.class, null, false),
                new Row("resolve-failed", false, NoMoney.class, "ANY", false),
                new Row("resolve-tombstoned", false, NoMoney.class, "REFERENCE_TOMBSTONED", false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    void fixtureIsClassified(Row row) throws IOException {
        JsonNode response = JSON.readTree(Files.readString(FIXTURES.resolve(row.fixture() + ".json"))).get("response");
        String body = response.get("body").toString().replace("<any>", "ANY");
        ProviderAnswer answer = ProviderClient.answer(response.get("status").asInt(), body, row.byReference());
        assertThat(answer).isInstanceOf(row.expected());
        if (answer instanceof NoMoney n && row.code() != null) {
            assertThat(n.code()).isEqualTo(row.code());
        }
        if (answer instanceof Uncertain u) {
            assertThat(u.code()).isEqualTo(row.code());
            assertThat(u.alert()).isEqualTo(row.alert());
        }
    }

    @Test
    void theAttentionFlagSurvivesParsing() throws IOException {
        JsonNode response = JSON.readTree(Files.readString(FIXTURES.resolve("status-attention.json"))).get("response");
        ProviderAnswer answer = ProviderClient.answer(200, response.get("body").toString(), true);
        assertThat(((Processing) answer).p().attention()).isTrue();
    }

    @Test
    void successCarriesTheLedgerTransactionId() throws IOException {
        JsonNode response = JSON.readTree(Files.readString(FIXTURES.resolve("create-succeeded.json"))).get("response");
        ProviderAnswer answer = ProviderClient.answer(201, response.get("body").toString(), false);
        var p = ((Succeeded) answer).p();
        assertThat(p.ledgerTransactionId()).hasToString("7e000000-0000-4000-8000-000000000001");
        assertThat(p.amountMinor()).isEqualTo(45000);
        assertThat(p.currency()).isEqualTo("INR");
    }

    /** Statuses and codes the fixtures do not cover: every one is unknown, with an alert for a 4xx. */
    @Test
    void everyOtherAnswerIsUncertain() {
        record Case(int status, String code, boolean alert) {
        }
        for (Case c : List.of(new Case(400, "INVALID_REQUEST", true), new Case(401, "BAD_KEY", true),
                new Case(403, "FORBIDDEN", true), new Case(404, "NOT_FOUND", true), new Case(408, "TIMEOUT", true),
                new Case(409, "KEY_MISMATCH", true), new Case(409, "IDEMPOTENCY_CONFLICT", true),
                new Case(409, "REFERENCE_ALREADY_USED", true), new Case(422, "SOMETHING_NEW", true),
                new Case(429, "RATE_LIMITED", true), new Case(500, "INTERNAL", false), new Case(503, "DOWN", false))) {
            ProviderAnswer answer = ProviderClient.answer(c.status(), "{\"code\":\"" + c.code() + "\",\"message\":\"x\"}",
                    false);
            assertThat(answer).as(c.toString()).isEqualTo(new Uncertain(c.status() + ":" + c.code(), c.alert()));
        }
    }

    @Test
    void aDeclinedAuthorizeIsADefinitiveNoMoneyAnswerNotAnError() {
        String declined = "{\"paymentId\":\"9a000000-0000-4000-8000-000000000001\",\"reference\":\"r\","
                + "\"status\":\"DECLINED\",\"amountMinor\":1,\"currency\":\"INR\"}";
        assertThat(ProviderClient.answer(200, declined, false)).isEqualTo(new NoMoney("DECLINED"));
    }

    @Test
    void anUnreadableOrUnknownBodyIsUncertainNeverAFailure() {
        assertThat(ProviderClient.answer(200, "not json", false)).isEqualTo(new Uncertain("BAD_BODY", true));
        assertThat(ProviderClient.answer(201, "", false)).isEqualTo(new Uncertain("BAD_BODY", true));
        String odd = "{\"paymentId\":\"9a000000-0000-4000-8000-000000000001\",\"reference\":\"r\","
                + "\"status\":\"refunded\",\"amountMinor\":1,\"currency\":\"INR\"}";
        assertThat(ProviderClient.answer(200, odd, false)).isEqualTo(new Uncertain("BAD_BODY", true));
    }

    @Test
    void aFailedObjectWithoutACodeStillFailsDefinitively() {
        ProviderModels.ProviderPayment p = new ProviderModels.ProviderPayment(null, "r", "failed", 1, "INR", null,
                null, false);
        assertThat(ProviderAnswer.classify(201, null, p)).isEqualTo(new NoMoney("FAILED"));
    }
}
