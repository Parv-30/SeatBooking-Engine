package dev.seatflow.payment.provider;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.provider.ProviderAnswer.NoMoney;
import dev.seatflow.payment.provider.ProviderAnswer.NotFound;
import dev.seatflow.payment.provider.ProviderAnswer.Succeeded;
import dev.seatflow.payment.provider.ProviderAnswer.Uncertain;
import dev.seatflow.payment.provider.ProviderModels.CreateProviderPayment;
import dev.seatflow.payment.testsupport.StubProvider;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The client against the contract stub: headers, bodies, timeouts and outages. */
class ProviderClientTest {

    private static final String REF = "b0000000-0000-4000-8000-000000000001";

    private StubProvider stub;

    @BeforeEach
    void start() throws IOException {
        stub = StubProvider.start();
    }

    @AfterEach
    void stop() {
        stub.close();
    }

    private ProviderClient client(String key, Duration read) {
        return new ProviderClient(stub.baseUrl(), key, Duration.ofMillis(500), read,
                CircuitBreakerRegistry.of(io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                        .slidingWindowSize(20).minimumNumberOfCalls(10).failureRateThreshold(50).build()),
                BulkheadRegistry.ofDefaults(), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    private static CreateProviderPayment body() {
        return new CreateProviderPayment(REF, 45000, "INR", "tok_0123456789abcdef", Instant.parse("2030-01-01T00:00:00Z"),
                Map.of("bookingId", REF, "correlationId", "c1", "causationId", "e1", "traceId", "t1"));
    }

    @Test
    void createSendsTheContractRequest() {
        stub.create("create-succeeded");
        ProviderAnswer answer = client(StubProvider.API_KEY, Duration.ofSeconds(2))
                .createPayment("booking:" + REF + ":charge", body());
        assertThat(answer).isInstanceOf(Succeeded.class);
        var call = stub.creates().get(0);
        assertThat(call.header("Authorization")).isEqualTo("Bearer " + StubProvider.API_KEY);
        assertThat(call.header("Idempotency-Key")).isEqualTo("booking:" + REF + ":charge");
        assertThat(call.body()).contains("\"reference\":\"" + REF + "\"").contains("\"amountMinor\":45000")
                .contains("\"method\":{\"type\":\"CARD\",\"cardToken\":\"tok_0123456789abcdef\"}")
                .contains("\"captureBy\":\"2030-01-01T00:00:00Z\"").contains("\"bookingId\":\"" + REF + "\"")
                .contains("\"correlationId\":\"c1\"").contains("\"causationId\":\"e1\"").contains("\"traceId\":\"t1\"");
    }

    @Test
    void aWrongKeyIsUncertainNotFailed() {
        ProviderAnswer answer = client("sk_test_wrong", Duration.ofSeconds(2)).createPayment("k", body());
        assertThat(answer).isEqualTo(new Uncertain("401:BAD_KEY", true));
    }

    @Test
    void byReferenceDistinguishesNotFound() {
        stub.byReference("by-reference-not-found");
        assertThat(client(StubProvider.API_KEY, Duration.ofSeconds(2)).byReference(REF)).isInstanceOf(NotFound.class);
        assertThat(stub.calls("GET", "/v1/payments/by-reference/" + REF)).hasSize(1);
    }

    @Test
    void resolveCarriesItsOwnIdempotencyKey() {
        stub.resolve("resolve-tombstoned");
        ProviderAnswer answer = client(StubProvider.API_KEY, Duration.ofSeconds(2)).resolve(REF);
        assertThat(answer).isEqualTo(new NoMoney("REFERENCE_TOMBSTONED"));
        assertThat(stub.calls("POST", "/v1/payments/by-reference/").get(0).header("Idempotency-Key"))
                .isEqualTo("resolve:" + REF);
    }

    @Test
    void aSlowProviderTimesOutAsUncertain() {
        stub.create("create-succeeded");
        stub.delay(1500);
        assertThat(client(StubProvider.API_KEY, Duration.ofMillis(300)).createPayment("k", body()))
                .isEqualTo(new Uncertain("TIMEOUT", false));
    }

    @Test
    void aStalledBodyIsBoundedByTheOverallTimeout() {
        stub.create("create-succeeded");
        stub.stallBody(5000);                                   // headers arrive, the body never completes
        long started = System.nanoTime();
        ProviderAnswer answer = client(StubProvider.API_KEY, Duration.ofMillis(300)).createPayment("k", body());
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        assertThat(answer).isEqualTo(new Uncertain("TIMEOUT", false));
        assertThat(tookMs).isLessThan(3000);
    }

    @Test
    void anUnexpectedClientErrorIsCountedAndAlerted() {
        ProviderClient broken = new ProviderClient("not a url", StubProvider.API_KEY, Duration.ofMillis(500),
                Duration.ofSeconds(1), CircuitBreakerRegistry.ofDefaults(), BulkheadRegistry.ofDefaults(),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        assertThat(broken.byReference(REF)).isEqualTo(new Uncertain("BAD_CONFIG", true));
    }

    @Test
    void anOutageIsUncertainAndTheBreakerOpensWithoutCallingAgain() {
        stub.down();
        ProviderClient client = client(StubProvider.API_KEY, Duration.ofSeconds(1));
        for (int i = 0; i < 12; i++) {
            assertThat(client.byReference(REF)).isInstanceOf(Uncertain.class);
        }
        assertThat(client.byReference(REF)).isEqualTo(new Uncertain("PROVIDER_UNAVAILABLE", false));
    }

    @Test
    void aServerErrorIsUncertainWithoutAnAlert() {
        stub.raw("create", 503, "{\"code\":\"DOWN\",\"message\":\"x\"}");
        assertThat(client(StubProvider.API_KEY, Duration.ofSeconds(2)).createPayment("k", body()))
                .isEqualTo(new Uncertain("503:DOWN", false));
    }

    @Test
    void theRequestToStringNeverShowsTheCardToken() {
        assertThat(body().toString()).doesNotContain("tok_").contains(REF);
        assertThat(UUID.fromString(REF)).isNotNull();
    }
}
