package dev.seatflow.booking.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Payment's side of what Booking calls: the Keycloak token endpoint and {@code GET /internal/v1/refund-policies/active}
 * (shape of {@code PolicyService.Policy}). It checks the bearer token it issued, so a test proves a service token
 * reached Payment. It can be stopped and restarted on the same port (an outage) or made to answer 503.
 */
public final class StubPayment implements AutoCloseable {

    public static final String TOKEN = "stub-service-token";
    public static final String DEFAULT_POLICY_ID = "11111111-1111-1111-1111-111111111111";

    private final AtomicInteger policyCalls = new AtomicInteger();
    private final AtomicInteger tokenCalls = new AtomicInteger();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private volatile String policyBody = body(DEFAULT_POLICY_ID, 3);
    private volatile int policyStatus = 200;
    private HttpServer server;
    private int port;

    public static StubPayment start() throws IOException {
        StubPayment stub = new StubPayment();
        stub.listen(0);
        return stub;
    }

    public static String body(String policyId, int version) {
        return "{\"policyId\":\"" + policyId + "\",\"version\":" + version + ",\"slabs\":["
                + "{\"minSeconds\":172800,\"inclusive\":false,\"percent\":90},"
                + "{\"minSeconds\":43200,\"inclusive\":true,\"percent\":75},"
                + "{\"minSeconds\":14400,\"inclusive\":true,\"percent\":50},"
                + "{\"minSeconds\":0,\"inclusive\":true,\"percent\":0}]}";
    }

    private void listen(int wanted) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", wanted), 0);
        port = server.getAddress().getPort();
        server.createContext("/token", exchange -> {
            tokenCalls.incrementAndGet();
            reply(exchange, 200,
                "{\"access_token\":\"" + TOKEN + "\",\"expires_in\":300,\"token_type\":\"Bearer\"}");
        });
        server.createContext("/internal/v1/refund-policies/active", exchange -> {
            policyCalls.incrementAndGet();
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            authorizations.add(String.valueOf(authorization));
            if (!("Bearer " + TOKEN).equals(authorization)) {
                reply(exchange, 401, "{\"code\":\"UNAUTHORIZED\"}");
                return;
            }
            reply(exchange, policyStatus, policyStatus == 200 ? policyBody : "{\"code\":\"NO_ACTIVE_POLICY\"}");
        });
        server.start();
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    public String url() {
        return "http://127.0.0.1:" + port;
    }

    public String tokenUrl() {
        return url() + "/token";
    }

    /** How many times a service token was requested. */
    public int tokenCalls() {
        return tokenCalls.get();
    }

    public int policyCalls() {
        return policyCalls.get();
    }

    public List<String> authorizations() {
        return authorizations;
    }

    public void policy(String policyId, int version) {
        policyBody = body(policyId, version);
    }

    public void policyStatus(int status) {
        policyStatus = status;
    }

    /** A Payment outage: connections are refused until {@link #restart()}. */
    public void stop() {
        server.stop(0);
    }

    public void restart() throws IOException {
        listen(port);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public static String newId() {
        return UUID.randomUUID().toString();
    }
}
