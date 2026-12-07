package dev.seatflow.platform.web;

import static dev.seatflow.platform.testsupport.TestWebApp.send;
import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.platform.testsupport.TestIssuer;
import dev.seatflow.platform.testsupport.TestWebApp;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@ExtendWith(OutputCaptureExtension.class)
class WebTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static TestIssuer issuer;
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        issuer = new TestIssuer();
        app = TestWebApp.start(new Class<?>[0], issuer.securityProperties());
    }

    @AfterAll
    static void stop() {
        app.close();
        issuer.close();
    }

    private static HttpResponse<String> get(String path, String token) {
        return send(app, "GET", path, null, "Authorization", "Bearer " + token);
    }

    private static HttpResponse<String> get(String path, String token, String correlationId) {
        return send(app, "GET", path, null,
                "Authorization", "Bearer " + token, "X-Correlation-Id", correlationId);
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message");
        assertThat(body.get("code").asString()).isEqualTo(code);
    }

    @Test
    void mdcDoesNotLeakBetweenRequests() {
        String token = issuer.token("customer");
        var first = get("/v1/things/1", token, "first-request");
        var second = get("/v1/things/2", token);
        assertThat(first.body()).contains("first-request");
        assertThat(first.headers().firstValue("X-Correlation-Id")).contains("first-request");
        assertThat(second.body()).doesNotContain("first-request");
    }

    @Test
    void logsOneJsonLinePerRequestWithRoutePatternAndWithoutCredentials(CapturedOutput output) {
        String token = issuer.token("customer");
        get("/v1/things/secret-id-4711?q=secret-query", token, "log-line-test");

        // The line is written after the response, so wait for it briefly.
        await(() -> output.getOut().contains("log-line-test"));
        var lines = output.getOut().lines().filter(line -> line.contains("log-line-test")).toList();
        assertThat(lines).hasSize(1);
        JsonNode line = JSON.readTree(lines.get(0));
        assertThat(line.get("correlationId").asString()).isEqualTo("log-line-test");
        assertThat(line.get("traceId").asString()).matches("[0-9a-f]{32}");
        assertThat(line.get("method").asString()).isEqualTo("GET");
        assertThat(line.get("route").asString()).isEqualTo("/v1/things/{id}");
        assertThat(line.get("status").asInt()).isEqualTo(200);
        assertThat(line.has("durationMs")).isTrue();
        assertThat(output.getAll()).doesNotContain(token, "secret-id-4711", "secret-query");
    }

    @Test
    void anUnexpectedErrorIsGenericInTheBodyAndTheLog(CapturedOutput output) {
        var response = get("/v1/boom", issuer.token("customer"), "boom-test");
        assertError(response, 500, "INTERNAL");
        assertThat(response.body()).doesNotContain(TestWebApp.SECRET_IN_EXCEPTION, "IllegalState");
        // The exception message may be built from request data, so it is not logged either.
        assertThat(output.getAll())
                .contains("java.lang.IllegalStateException")
                .doesNotContain(TestWebApp.SECRET_IN_EXCEPTION);
    }

    @Test
    void badRequestAndNotFoundUseTheErrorBody() {
        String token = issuer.token("customer");
        var bad = send(app, "POST", "/v1/things", "{not json",
                "Authorization", "Bearer " + token, "Content-Type", "application/json");
        assertError(bad, 400, "BAD_REQUEST");
        assertError(get("/v1/does-not-exist", token), 404, "NOT_FOUND");
    }

    @Test
    void unauthorizedAndForbiddenUseTheErrorBodyAndStillEchoTheCorrelationId() {
        var anonymous = send(app, "GET", "/v1/things/1", null, "X-Correlation-Id", "anon-1");
        assertError(anonymous, 401, "UNAUTHORIZED");
        assertThat(anonymous.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(anonymous.headers().firstValue("X-Correlation-Id")).contains("anon-1");
        assertError(get("/internal/v1/probe", issuer.token("customer")), 403, "FORBIDDEN");
    }

    @Test
    void healthNeedsNoToken() {
        assertThat(send(app, "GET", "/actuator/health", null).statusCode()).isEqualTo(200);
    }

    private static void await(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }
}
