package dev.seatflow.booking.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Payment's side of what Booking calls: the Keycloak token endpoint, {@code GET /internal/v1/refund-policies/active}
 * (shape of {@code PolicyService.Policy}) and {@code /internal/v1/payments} (create and by-booking, as
 * {@code InternalPaymentController}). It checks the bearer token it issued, so a test proves a service token
 * reached Payment. It can be stopped and restarted on the same port (an outage) or made to answer 503.
 *
 * <p>A create behaves as the real one: the idempotency key must be {@code booking:{id}:charge}; a booking that has a
 * payment is answered with it <b>before</b> any other check (so a replay after {@code payBy} is 202); a new one past
 * {@code payBy} is {@code 409 PAY_BY_EXPIRED}. A test scripts other answers with {@link #queueCreate}:
 * {@code "status:CODE"} (for example {@code "409:BOOKING_CLOSED"}, or a bare {@code "500"}), {@code "drop"} (the
 * payment is stored but the connection closes without a reply), {@code "slow"} (stored, answered after 3 s) and
 * {@code "raw:STATUS:BODY"}.
 */
public final class StubPayment implements AutoCloseable {

    public static final String TOKEN = "stub-service-token";
    public static final String DEFAULT_POLICY_ID = "11111111-1111-1111-1111-111111111111";

    /** One recorded call of {@code /internal/v1/payments}. */
    public record Create(String idempotencyKey, JsonNode body, String authorization, String correlationId,
            String traceparent) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<Create> creates = new CopyOnWriteArrayList<>();
    private final Map<String, UUID> payments = new ConcurrentHashMap<>();
    private final Deque<String> createScript = new ArrayDeque<>();
    private final AtomicInteger policyCalls = new AtomicInteger();
    private final AtomicInteger tokenCalls = new AtomicInteger();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private volatile String policyBody = body(DEFAULT_POLICY_ID, 3);
    private volatile int policyStatus = 200;
    private HttpServer server;
    private int port;

    private volatile Runnable beforeCreateAnswer;
    private final Map<String, ObjectNode> reports = new ConcurrentHashMap<>();
    private final List<String> reads = new CopyOnWriteArrayList<>();

    /**
     * What by-booking answers for this booking (shape of Payment's {@code PaymentDetail}), for a payment the stub
     * already holds or a new one. The returned node is live: a test adds what its case needs.
     */
    public ObjectNode report(UUID bookingId, String status, long amountPaise) {
        UUID paymentId = payments.computeIfAbsent(bookingId.toString(), id -> UUID.randomUUID());
        ObjectNode report = JSON.createObjectNode().put("paymentId", paymentId.toString())
                .put("bookingId", bookingId.toString()).put("status", status).put("amountPaise", amountPaise)
                .put("currency", "INR").put("refundForced", false);
        reports.put(bookingId.toString(), report);
        return report;
    }

    /** Payment has no record of this booking at all: by-booking answers 404. */
    public void forget(UUID bookingId) {
        reports.remove(bookingId.toString());
        payments.remove(bookingId.toString());
    }

    private volatile long readDelayMillis;

    /** Every by-booking answer takes this long from now on. */
    public void slowReads(long millis) {
        readDelayMillis = millis;
    }

    /** How often by-booking was asked about this booking. */
    public long reads(UUID bookingId) {
        return reads.stream().filter(bookingId.toString()::equals).count();
    }

    /** Runs once, after the next create arrived and before it is answered (what happens while a call is in flight). */
    public void beforeNextCreateAnswer(Runnable action) {
        beforeCreateAnswer = action;
    }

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
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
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
        server.createContext("/internal/v1/payments", this::payments);
        server.start();
    }

    private void payments(HttpExchange exchange) throws IOException {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (!("Bearer " + TOKEN).equals(authorization)) {
            reply(exchange, 401, "{\"code\":\"UNAUTHORIZED\"}");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (exchange.getRequestMethod().equals("GET")) {
            String bookingId = path.substring(path.lastIndexOf('/') + 1);
            UUID paymentId = payments.get(bookingId);
            reads.add(bookingId);
            if (readDelayMillis > 0) {
                try {
                    Thread.sleep(readDelayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            ObjectNode report = reports.get(bookingId);
            if (report != null) {
                reply(exchange, 200, report.toString());
                return;
            }
            if (paymentId == null) {
                reply(exchange, 404, "{\"code\":\"PAYMENT_NOT_FOUND\",\"message\":\"Not Found\"}");
                return;
            }
            reply(exchange, 200, "{\"paymentId\":\"" + paymentId + "\",\"bookingId\":\"" + bookingId
                    + "\",\"status\":\"INITIATED\",\"amountPaise\":50000,\"currency\":\"INR\",\"ledgerTransactionId\":null,"
                    + "\"failureCode\":null,\"escalationReason\":null,\"postedPaise\":null,\"postedCurrency\":null,"
                    + "\"refundForced\":false,\"refund\":null}");
            return;
        }
        JsonNode body = JSON.readTree(raw);
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        creates.add(new Create(key, body, authorization, exchange.getRequestHeaders().getFirst("X-Correlation-Id"),
                exchange.getRequestHeaders().getFirst("traceparent")));
        String bookingId = body.path("bookingId").asText();
        Runnable meanwhile = beforeCreateAnswer;
        beforeCreateAnswer = null;
        if (meanwhile != null) {
            meanwhile.run();
        }
        String scripted;
        synchronized (createScript) {
            scripted = createScript.poll();
        }
        if (scripted != null && scripted.startsWith("raw:")) {
            String[] parts = scripted.split(":", 3);
            reply(exchange, Integer.parseInt(parts[1]), parts[2].replace("{bookingId}", bookingId));
            return;
        }
        if (scripted != null && !scripted.equals("drop") && !scripted.equals("slow")) {
            String[] parts = scripted.split(":", 2);
            reply(exchange, Integer.parseInt(parts[0]),
                    parts.length > 1 ? "{\"code\":\"" + parts[1] + "\",\"message\":\"x\"}" : "");
            return;
        }
        if (!("booking:" + bookingId + ":charge").equals(key)) {
            reply(exchange, 400, "{\"code\":\"IDEMPOTENCY_KEY_REQUIRED\"}");
            return;
        }
        if (!payments.containsKey(bookingId) && !Instant.now().isBefore(Instant.parse(body.path("payBy").asText()))) {
            reply(exchange, 409, "{\"code\":\"PAY_BY_EXPIRED\"}");
            return;
        }
        UUID paymentId = payments.computeIfAbsent(bookingId, id -> UUID.randomUUID());
        if ("drop".equals(scripted)) {
            exchange.close();
            return;
        }
        if ("slow".equals(scripted)) {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        reply(exchange, 202, "{\"paymentId\":\"" + paymentId + "\",\"bookingId\":\"" + bookingId
                + "\",\"status\":\"INITIATED\",\"addedLater\":true}");
    }

    /** The answers of the next creates, one each. */
    public void queueCreate(String... answers) {
        synchronized (createScript) {
            createScript.addAll(List.of(answers));
        }
    }

    /** The recorded creates for one booking. */
    public List<Create> creates(UUID bookingId) {
        return creates.stream().filter(c -> c.body().path("bookingId").asText().equals(bookingId.toString())).toList();
    }

    /** The payment this stub holds for the booking, or null. */
    public UUID paymentOf(UUID bookingId) {
        return payments.get(bookingId.toString());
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
