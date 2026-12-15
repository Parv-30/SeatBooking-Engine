package dev.seatflow.booking.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Seat's internal reservation API for Booking's tests, serving the shared fixtures of {@code tests/contracts/seat}
 * (the same files the e2e replay sends to the real Seat). It does not answer blindly:
 * <ul>
 *   <li>{@code reservedUntil} is replaced with a future time (default 10 minutes ahead, {@link #reservedUntilIn});</li>
 *   <li>the caller's {@code bookingId} and seat ids are echoed (a reserve carries no seat ids: they come from
 *       {@link #seatsForHold}), with ownership versions that stay the same on a replay;</li>
 *   <li>it keeps what it reserved, so a release with the right versions frees, an unknown booking is
 *       "already released", and other versions are {@code STALE_OWNERSHIP}.</li>
 * </ul>
 * A confirm of rows it already confirmed answers {@code confirm-already}, and one of rows it {@link #expire}d
 * answers {@code confirm-lost}.
 * A scripted name {@code status:503} answers that bare status (for what no fixture covers).
 * A test scripts failures with {@link #queueReserve}, {@link #queueRelease}, {@link #queueConfirm},
 * {@link #commitButDropNextReserveReply}, {@link #delayNextReserve} and {@link #unauthorizedNext}. Every call is
 * recorded, with the bearer token it carried.
 */
public final class StubSeat implements AutoCloseable {

    private static final Path FIXTURES = Path.of("../../tests/contracts/seat");
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Call(String method, String path, JsonNode body, String authorization) {
    }

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<String, List<String>> holdSeats = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Long>> reserved = new ConcurrentHashMap<>();
    private final Deque<String> reserveScript = new ArrayDeque<>();
    private final Deque<String> releaseScript = new ArrayDeque<>();
    private final Deque<String> confirmScript = new ArrayDeque<>();
    private final AtomicLong versions = new AtomicLong(100);
    private final java.util.Set<UUID> confirmed = ConcurrentHashMap.newKeySet();
    private final java.util.Set<UUID> expired = ConcurrentHashMap.newKeySet();
    private volatile int dropConfirmReplies;
    private volatile int dropReleaseReplies;
    private volatile Runnable beforeConfirmAnswer;

    /** Runs once, after the next confirm committed in Seat and before it is answered. */
    public void beforeNextConfirmAnswer(Runnable action) {
        beforeConfirmAnswer = action;
    }
    private final String expectedToken;
    private volatile Duration reservedUntilIn = Duration.ofMinutes(10);
    private volatile int unauthorized;
    private volatile int dropReplies;
    private volatile long delayMillis;
    private volatile long latencyMillis;
    private volatile long confirmLatencyMillis;
    private final java.util.concurrent.atomic.AtomicInteger confirmsRunning = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger confirmsMax = new java.util.concurrent.atomic.AtomicInteger();
    private HttpServer server;

    public StubSeat(String expectedToken) throws IOException {
        this.expectedToken = expectedToken;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/internal/v1/reservations", this::handle);
        server.start();
    }

    public static StubSeat start() throws IOException {
        return new StubSeat(StubPayment.TOKEN);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // ---- scripting ----

    /** The seats a reserve for this hold answers with. */
    public void seatsForHold(String holdId, String... seatIds) {
        holdSeats.put(holdId, List.of(seatIds));
    }

    public void reservedUntilIn(Duration d) {
        reservedUntilIn = d;
    }

    /** The next reserve calls answer these fixtures (by name, e.g. {@code reserve-in-progress}), one each. */
    public synchronized void queueReserve(String... fixtures) {
        reserveScript.addAll(List.of(fixtures));
    }

    public synchronized void queueRelease(String... fixtures) {
        releaseScript.addAll(List.of(fixtures));
    }

    public synchronized void queueConfirm(String... fixtures) {
        confirmScript.addAll(List.of(fixtures));
    }

    /** The next reserve is committed in Seat (rows exist) but the reply is lost: the connection just closes. */
    public void commitButDropNextReserveReply() {
        dropReplies++;
    }

    /** The next release is done in Seat (rows gone) but the reply is lost: the connection just closes. */
    public void commitButDropNextReleaseReply() {
        dropReleaseReplies++;
    }

    /** The next confirm is committed in Seat but the reply is lost: the connection just closes. */
    public void commitButDropNextConfirmReply() {
        dropConfirmReplies++;
    }

    /** Seat's sweeper deleted the booking's rows. */
    public void expire(UUID bookingId) {
        reserved.remove(bookingId);
        expired.add(bookingId);
    }

    public boolean isConfirmed(UUID bookingId) {
        return confirmed.contains(bookingId);
    }

    public List<Call> confirmCalls(UUID bookingId) {
        return calls("POST", "/internal/v1/reservations/" + bookingId + "/confirm");
    }

    /** The next reserve answers after this long (a timeout when longer than the client's read timeout). */
    public void delayNextReserve(Duration d) {
        delayMillis = d.toMillis();
    }

    /** Every reserve takes this long (after it committed), so overlapping workers would show. */
    public void reserveLatency(Duration d) {
        latencyMillis = d.toMillis();
    }

    /** Every confirm takes this long before it is answered (Seat's own work), so a slow or sequential worker shows. */
    public void confirmLatency(Duration d) {
        confirmLatencyMillis = d.toMillis();
    }

    /** The most confirms that were being served at one moment. */
    public int maxConcurrentConfirms() {
        return confirmsMax.get();
    }

    public void unauthorizedNext(int n) {
        unauthorized = n;
    }

    // ---- inspection ----

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    public List<Call> calls(String method, String pathStartsWith) {
        return calls.stream().filter(c -> c.method().equals(method) && c.path().startsWith(pathStartsWith)).toList();
    }

    public List<Call> reserveCalls() {
        return calls("POST", "/internal/v1/reservations").stream().filter(c -> c.path().equals("/internal/v1/reservations")).toList();
    }

    public List<Call> releaseCalls() {
        return calls("DELETE", "/internal/v1/reservations/");
    }

    /** What Seat holds for the booking (seat to version), as it would after the answers so far. */
    public Map<String, Long> rows(UUID bookingId) {
        return new TreeMap<>(reserved.getOrDefault(bookingId, Map.of()));
    }

    /** Puts rows in as if an earlier reserve had committed. */
    public void putRows(UUID bookingId, Map<String, Long> rows) {
        reserved.put(bookingId, new ConcurrentHashMap<>(rows));
    }

    // ---- the server ----

    private static JsonNode fixture(String name) throws IOException {
        return JSON.readTree(Files.readString(FIXTURES.resolve(name + ".json"), StandardCharsets.UTF_8));
    }

    private synchronized String scripted(Deque<String> script) {
        return script.poll();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode body = raw.isBlank() ? null : JSON.readTree(raw);
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        calls.add(new Call(method, path, body, authorization));
        if (unauthorized > 0 || !("Bearer " + expectedToken).equals(authorization)) {
            unauthorized = Math.max(0, unauthorized - 1);
            reply(exchange, 401, JSON.createObjectNode().put("code", "UNAUTHORIZED").toString());
            return;
        }
        try {
            if (method.equals("POST") && path.equals("/internal/v1/reservations")) {
                reserve(exchange, body);
            } else if (method.equals("POST") && path.endsWith("/confirm")) {
                confirm(exchange, bookingIdOf(path), body);
            } else if (method.equals("DELETE")) {
                release(exchange, bookingIdOf(path), body);
            } else {
                reply(exchange, 404, "{\"code\":\"NOT_FOUND\"}");
            }
        } catch (RuntimeException e) {
            reply(exchange, 500, "{\"code\":\"INTERNAL\"}");
        }
    }

    private static UUID bookingIdOf(String path) {
        String[] parts = path.split("/");
        return UUID.fromString(parts[4]);
    }

    private void serve(HttpExchange exchange, String fixture, ObjectNode echoed) throws IOException {
        if (fixture.startsWith("status:")) { // a bare status with a transient-looking body, for what no fixture covers
            reply(exchange, Integer.parseInt(fixture.substring(7)), "{\"code\":\"REDIS_UNAVAILABLE\"}");
            return;
        }
        JsonNode f = fixture(fixture).path("response");
        ObjectNode response = f.path("body").deepCopy();
        echoed.fieldNames().forEachRemaining(name -> response.set(name, echoed.get(name)));
        exchange.getResponseHeaders().add("Retry-After", f.path("headers").path("Retry-After").asText("0"));
        reply(exchange, f.path("status").asInt(), response.toString());
    }

    /** Only the fields a fixture's body has are echoed, so an error fixture keeps its own shape. */
    private void serveWithEcho(HttpExchange exchange, String fixture, UUID bookingId, ObjectNode echo) throws IOException {
        if (fixture.startsWith("status:")) {
            serve(exchange, fixture, echo);
            return;
        }
        JsonNode f = fixture(fixture).path("response").path("body");
        ObjectNode only = JSON.createObjectNode();
        if (f.has("bookingId")) {
            only.put("bookingId", bookingId.toString());
        }
        echo.fieldNames().forEachRemaining(name -> {
            if (f.has(name)) {
                only.set(name, echo.get(name));
            }
        });
        serve(exchange, fixture, only);
    }

    private ArrayNode seatList(Map<String, Long> rows) {
        ArrayNode list = JSON.createArrayNode();
        new TreeMap<>(rows).forEach((seat, version) -> list.addObject().put("seatId", seat).put("ownershipVersion", version));
        return list;
    }

    private void reserve(HttpExchange exchange, JsonNode body) throws IOException {
        UUID bookingId = UUID.fromString(body.path("bookingId").asText());
        String scripted = scripted(reserveScript);
        Map<String, Long> committed = null;
        if (scripted == null || scripted.equals("reserve-ok")) {
            committed = reserved.computeIfAbsent(bookingId, id -> {
                Map<String, Long> made = new ConcurrentHashMap<>();
                holdSeats.getOrDefault(body.path("holdId").asText(), List.of("A1", "A2"))
                        .forEach(seat -> made.put(seat, versions.incrementAndGet()));
                return made;
            });
        }
        long delay = delayMillis + latencyMillis;
        delayMillis = 0;
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        ObjectNode echo = JSON.createObjectNode();
        if (scripted == null || scripted.equals("reserve-ok")) {
            Map<String, Long> rows = committed;
            if (dropReplies > 0) {
                dropReplies--;
                exchange.close(); // committed, no reply
                return;
            }
            echo.set("seats", seatList(rows));
            echo.put("reservedUntil", Instant.now().plus(reservedUntilIn).toString());
            serveWithEcho(exchange, "reserve-ok", bookingId, echo);
            return;
        }
        serveWithEcho(exchange, scripted, bookingId, echo);
    }

    private void confirm(HttpExchange exchange, UUID bookingId, JsonNode body) throws IOException {
        String scripted = scripted(confirmScript);
        ObjectNode echo = JSON.createObjectNode();
        Map<String, Long> rows = new TreeMap<>();
        body.path("ownershipVersions").fields().forEachRemaining(e -> rows.put(e.getKey(), e.getValue().asLong()));
        echo.set("seats", seatList(rows));
        if (scripted != null) {
            serveWithEcho(exchange, scripted, bookingId, echo);
            return;
        }
        if (expired.contains(bookingId)) {
            serveWithEcho(exchange, "confirm-lost", bookingId, echo);
            return;
        }
        boolean again = !confirmed.add(bookingId);
        confirmsMax.accumulateAndGet(confirmsRunning.incrementAndGet(), Math::max);
        try {
            if (confirmLatencyMillis > 0) {
                Thread.sleep(confirmLatencyMillis);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            confirmsRunning.decrementAndGet();
        }
        Runnable meanwhile = beforeConfirmAnswer;
        beforeConfirmAnswer = null;
        if (meanwhile != null) {
            meanwhile.run();
        }
        if (dropConfirmReplies > 0) {
            dropConfirmReplies--;
            exchange.close(); // committed, no reply
            return;
        }
        serveWithEcho(exchange, again ? "confirm-already" : "confirm-ok", bookingId, echo);
    }

    private void release(HttpExchange exchange, UUID bookingId, JsonNode body) throws IOException {
        String scripted = scripted(releaseScript);
        Map<String, Long> asked = new TreeMap<>();
        body.path("ownershipVersions").fields().forEachRemaining(e -> asked.put(e.getKey(), e.getValue().asLong()));
        ObjectNode echo = JSON.createObjectNode();
        if (scripted != null) {
            echo.set("released", seatList(asked));
            echo.set("alreadyReleased", seatList(asked));
            serveWithEcho(exchange, scripted, bookingId, echo);
            return;
        }
        Map<String, Long> rows = reserved.getOrDefault(bookingId, new ConcurrentHashMap<>());
        if (!asked.keySet().containsAll(rows.keySet())) {
            // as the real Seat (release.go): a release must name every seat the booking holds
            reply(exchange, 400, "{\"code\":\"VALIDATION_ERROR\",\"message\":\"ownershipVersions must name every seat of the booking\"}");
            return;
        }
        List<String> stale = new ArrayList<>();
        Map<String, Long> released = new TreeMap<>();
        Map<String, Long> already = new TreeMap<>();
        asked.forEach((seat, version) -> {
            Long held = rows.get(seat);
            if (held == null) {
                already.put(seat, version);
            } else if (held.equals(version)) {
                released.put(seat, version);
            } else {
                stale.add(seat);
            }
        });
        if (!stale.isEmpty()) {
            ArrayNode ids = JSON.createArrayNode();
            stale.forEach(ids::add);
            echo.set("seatIds", ids);
            serveWithEcho(exchange, "release-stale", bookingId, echo);
            return;
        }
        released.keySet().forEach(rows::remove);
        if (dropReleaseReplies > 0) {
            dropReleaseReplies--;
            exchange.close(); // released, no reply
            return;
        }
        echo.set("released", seatList(released));
        echo.set("alreadyReleased", seatList(already));
        serveWithEcho(exchange, released.isEmpty() ? "release-already" : "release-ok", bookingId, echo);
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
