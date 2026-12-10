package dev.seatflow.booking.seat;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.seatflow.platform.security.ServiceTokenProvider;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** The classification of every Seat answer (RFC 0002 6.3, 6.6, 7.2), against a server that answers what it is told. */
class SeatClientTest {

    private static final UUID BOOKING = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    private static final Map<String, Long> VERSIONS = Map.of("A1", 101L, "A2", 102L);
    private static final ReserveCommand CMD = new ReserveCommand(BOOKING, "show-1", "hold-1", "user-1", 1, 2, 3,
            Instant.parse("2026-12-07T10:10:00Z"));

    private HttpServer server;
    private volatile int status;
    private volatile String body;
    private volatile long delayMillis;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private int tokens;
    private SeatClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/token", ex -> {
            tokens++;
            send(ex, 200, "{\"access_token\":\"token-" + tokens + "\",\"expires_in\":300}");
        });
        server.createContext("/internal", ex -> {
            requests.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorizations.add(ex.getRequestHeaders().getFirst("Authorization"));
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            send(ex, status, body);
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("tokens", new ServiceTokenProvider(URI.create(base + "/token"), "seatflow-booking", "secret",
                Duration.ofSeconds(1), Duration.ofSeconds(1), Clock.systemUTC()));
        client = new SeatClient(base, Duration.ofMillis(500), Duration.ofMillis(400),
                beans.getBeanProvider(ServiceTokenProvider.class), CircuitBreakerRegistry.ofDefaults(),
                BulkheadRegistry.ofDefaults());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            ex.getResponseBody().write(bytes);
        }
        ex.close();
    }

    private void answer(int status, String code) {
        this.status = status;
        this.body = code == null ? null : "{\"code\":\"" + code + "\",\"message\":\"m\"}";
    }

    @Test
    void reserveOkIsReservedAndToleratesFieldsAddedLater() {
        answer(200, null);
        body = "{\"bookingId\":\"" + BOOKING + "\",\"seats\":[{\"seatId\":\"A1\",\"ownershipVersion\":101,\"extra\":1},"
                + "{\"seatId\":\"A2\",\"ownershipVersion\":102}],\"reservedUntil\":\"2026-12-07T10:10:00.123456Z\","
                + "\"newField\":{\"x\":true}}";

        var result = client.reserve(CMD);

        assertThat(result).isEqualTo(new ReserveResult.Reserved(VERSIONS, Instant.parse("2026-12-07T10:10:00.123456Z")));
        assertThat(requests).containsExactly("POST /internal/v1/reservations");
        assertThat(bodies.get(0)).isEqualTo("{\"bookingId\":\"" + BOOKING + "\",\"showId\":\"show-1\",\"holdId\":\"hold-1\","
                + "\"userId\":\"user-1\",\"showVersion\":1,\"fencing\":{\"generation\":2,\"counter\":3},"
                + "\"deadline\":\"2026-12-07T10:10:00Z\"}");
        assertThat(authorizations.get(0)).isEqualTo("Bearer token-1");
    }

    @Test
    void reserveClassification() {
        Map<String, ReserveResult> expected = new java.util.LinkedHashMap<>();
        expected.put("503 GENERATION_RECOVERING", new ReserveResult.Retry("GENERATION_RECOVERING"));
        expected.put("503 REDIS_UNAVAILABLE", new ReserveResult.Retry("REDIS_UNAVAILABLE"));
        expected.put("503 DB_UNAVAILABLE", new ReserveResult.Retry("DB_UNAVAILABLE"));
        expected.put("500 INTERNAL", new ReserveResult.Retry("INTERNAL"));
        expected.put("502 null", new ReserveResult.Retry("HTTP_502"));
        expected.put("409 RESERVE_IN_PROGRESS", new ReserveResult.Retry("RESERVE_IN_PROGRESS"));
        expected.put("401 UNAUTHORIZED", new ReserveResult.Retry("UNAUTHORIZED"));
        expected.put("408 null", new ReserveResult.Retry("HTTP_408"));
        expected.put("425 null", new ReserveResult.Retry("HTTP_425"));
        expected.put("429 RATE_LIMITED", new ReserveResult.Retry("HTTP_429"));
        for (String code : List.of("SEAT_CONFLICT", "HOLD_INVALID", "SHOW_VERSION_MISMATCH", "SHOW_NOT_BOOKABLE",
                "RESERVATION_EXPIRED")) {
            expected.put("409 " + code, new ReserveResult.Rejected(code));
        }
        expected.put("404 SHOW_NOT_FOUND", new ReserveResult.Rejected("SHOW_NOT_FOUND"));
        expected.put("400 VALIDATION_ERROR", new ReserveResult.ContractBug("VALIDATION_ERROR"));
        expected.put("403 FORBIDDEN", new ReserveResult.ContractBug("FORBIDDEN"));
        expected.put("413 TOO_LARGE", new ReserveResult.ContractBug("TOO_LARGE"));
        expected.put("409 BOOKING_ID_CONFLICT", new ReserveResult.ContractBug("BOOKING_ID_CONFLICT"));
        expected.put("404 SOMETHING_ELSE", new ReserveResult.ContractBug("SOMETHING_ELSE"));
        expected.put("409 UNKNOWN_CODE", new ReserveResult.ContractBug("UNKNOWN_CODE"));
        expected.put("422 null", new ReserveResult.ContractBug("HTTP_422"));
        for (var e : expected.entrySet()) {
            String[] parts = e.getKey().split(" ");
            answer(Integer.parseInt(parts[0]), parts[1].equals("null") ? null : parts[1]);
            assertThat(client.reserve(CMD)).as(e.getKey()).isEqualTo(e.getValue());
        }
    }

    @Test
    void aOkAnswerThatIsNotUsableIsARetryBecauseSeatMayHaveCommitted() {
        for (String bad : List.of("", "not json", "{}", "{\"bookingId\":\"" + BOOKING + "\",\"seats\":[]}",
                "{\"bookingId\":\"" + UUID.randomUUID() + "\",\"seats\":[{\"seatId\":\"A1\",\"ownershipVersion\":1}],"
                        + "\"reservedUntil\":\"2026-12-07T10:10:00Z\"}",
                "{\"bookingId\":\"" + BOOKING + "\",\"seats\":[{\"seatId\":\"A1\",\"ownershipVersion\":1}],\"reservedUntil\":\"soon\"}")) {
            status = 200;
            body = bad;
            assertThat(client.reserve(CMD)).as(bad).isEqualTo(new ReserveResult.Retry("BAD_RESPONSE"));
        }
    }

    @Test
    void aBodyOverTheCapIsNotBufferedAndIsUnusable() {
        status = 200;
        body = "{\"bookingId\":\"" + BOOKING + "\",\"pad\":\"" + "x".repeat(80_000) + "\"}";
        assertThat(client.reserve(CMD)).isEqualTo(new ReserveResult.Retry("BAD_RESPONSE"));
        status = 409;
        body = "{\"code\":\"SEAT_CONFLICT\",\"pad\":\"" + "x".repeat(80_000) + "\"}";
        assertThat(client.reserve(CMD)).as("the code is not read from an oversized body")
                .isEqualTo(new ReserveResult.ContractBug("HTTP_409"));
    }

    @Test
    void aTimeoutAndAnUnreachableSeatAreRetries() {
        answer(200, null);
        delayMillis = 1500;
        assertThat(client.reserve(CMD)).isEqualTo(new ReserveResult.Retry("SEAT_TIMEOUT"));
        server.stop(0);
        assertThat(client.reserve(CMD)).isInstanceOf(ReserveResult.Retry.class);
    }

    @Test
    void a401MakesTheClientFetchANewTokenNextTime() {
        answer(401, "UNAUTHORIZED");
        assertThat(client.reserve(CMD)).isEqualTo(new ReserveResult.Retry("UNAUTHORIZED"));
        assertThat(client.reserve(CMD)).isEqualTo(new ReserveResult.Retry("UNAUTHORIZED"));
        assertThat(authorizations).containsExactly("Bearer token-1", "Bearer token-2");
    }

    @Test
    void releaseSendsAJsonBodyWithDeleteAndClassifiesTheAnswer() {
        answer(200, null);
        body = "{\"bookingId\":\"" + BOOKING + "\",\"released\":[],\"alreadyReleased\":[]}";
        assertThat(client.release(BOOKING, VERSIONS, "CANCELLED")).isEqualTo(ReleaseResult.RELEASED);
        assertThat(requests).containsExactly("DELETE /internal/v1/reservations/" + BOOKING);
        assertThat(bodies.get(0)).isEqualTo("{\"ownershipVersions\":{\"A1\":101,\"A2\":102},\"reason\":\"CANCELLED\"}");

        Map<String, ReleaseResult> expected = new java.util.LinkedHashMap<>();
        expected.put("409 STALE_OWNERSHIP", ReleaseResult.STALE);
        expected.put("409 SEAT_CONFIRMED", ReleaseResult.BUG);
        expected.put("400 VALIDATION_ERROR", ReleaseResult.BUG);
        expected.put("503 REDIS_UNAVAILABLE", ReleaseResult.RETRY);
        expected.put("500 INTERNAL", ReleaseResult.RETRY);
        expected.put("401 UNAUTHORIZED", ReleaseResult.RETRY);
        expected.put("404 NOT_FOUND", ReleaseResult.RETRY);
        expected.put("409 OTHER", ReleaseResult.RETRY);
        for (var e : expected.entrySet()) {
            String[] parts = e.getKey().split(" ");
            answer(Integer.parseInt(parts[0]), parts[1]);
            assertThat(client.release(BOOKING, VERSIONS, "CANCELLED")).as(e.getKey()).isEqualTo(e.getValue());
        }
    }

    @Test
    void confirmClassification() {
        status = 200;
        body = "{\"bookingId\":\"" + BOOKING + "\",\"seats\":[],\"alreadyConfirmed\":false}";
        assertThat(client.confirm(BOOKING, VERSIONS)).isEqualTo(ConfirmResult.CONFIRMED);
        assertThat(requests).containsExactly("POST /internal/v1/reservations/" + BOOKING + "/confirm");
        assertThat(bodies.get(0)).isEqualTo("{\"ownershipVersions\":{\"A1\":101,\"A2\":102}}");
        Map<String, ConfirmResult> expected = new java.util.LinkedHashMap<>();
        expected.put("409 RESERVATION_LOST", ConfirmResult.LOST);
        expected.put("503 DB_UNAVAILABLE", ConfirmResult.RETRY);
        expected.put("500 INTERNAL", ConfirmResult.RETRY);
        expected.put("401 UNAUTHORIZED", ConfirmResult.RETRY);
        expected.put("408 null", ConfirmResult.RETRY);
        expected.put("429 RATE_LIMITED", ConfirmResult.RETRY);
        expected.put("400 VALIDATION_ERROR", ConfirmResult.BUG);
        expected.put("403 FORBIDDEN", ConfirmResult.BUG);
        for (var e : expected.entrySet()) {
            String[] parts = e.getKey().split(" ");
            answer(Integer.parseInt(parts[0]), parts[1]);
            assertThat(client.confirm(BOOKING, VERSIONS)).as(e.getKey()).isEqualTo(e.getValue());
        }
        // a 200 that does not name this booking is no confirmation: ask again
        for (String unusable : java.util.List.of("", "not json", "{}",
                "{\"bookingId\":\"" + java.util.UUID.randomUUID() + "\"}")) {
            status = 200;
            body = unusable;
            assertThat(client.confirm(BOOKING, VERSIONS)).as(unusable).isEqualTo(ConfirmResult.RETRY);
        }
    }

    @Test
    void withoutServiceCredentialsNothingIsSentAndTheResultIsARetry() {
        var noTokens = new SeatClient("http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofMillis(500),
                Duration.ofMillis(400), new StaticListableBeanFactory().getBeanProvider(ServiceTokenProvider.class),
                CircuitBreakerRegistry.ofDefaults(), BulkheadRegistry.ofDefaults());
        assertThat(noTokens.reserve(CMD)).isEqualTo(new ReserveResult.Retry("NO_SERVICE_TOKEN"));
        assertThat(noTokens.release(BOOKING, VERSIONS, "CANCELLED")).isEqualTo(ReleaseResult.RETRY);
        assertThat(requests).isEmpty();
    }
}
