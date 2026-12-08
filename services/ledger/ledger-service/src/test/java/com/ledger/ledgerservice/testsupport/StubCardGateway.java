package com.ledger.ledgerservice.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * The gateway simulator's card API in memory, with its rules: the key is looked up before anything
 * else, {@code {objectId}:{operation}} succeeds at most once, a refusal covers its attempt only,
 * {@code resolve} reports a success of the scope before the key's own refusal and otherwise
 * tombstones the scope, and a fault after the effect hits only the call that performed it.
 */
public final class StubCardGateway {

    public static final String SERVICE_KEY = "test-only-gateway-service-key";
    /** How long a timeout scenario holds the request; longer than the caller waits in tests. */
    public static final long STALL_MILLIS = 3000;

    public enum Scenario {
        SUCCESS, DECLINE, INSUFFICIENT_FUNDS, TIMEOUT_APPLIED, TIMEOUT_NOT_APPLIED,
        ERROR_500_APPLIED, ERROR_500_NOT_APPLIED, UNKNOWN_THEN_SUCCESS
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern KEY = Pattern.compile(
            "([A-Za-z0-9_-]{1,64}):(authorize|capture|void|refund|void-refund):[1-9][0-9]{0,8}");
    private static final Pattern BY_KEY = Pattern.compile("/v1/operations/by-key/([^/]+)(/resolve)?");
    private static final Pattern CHARGE_ACTION = Pattern.compile("/v1/charges/([^/]+)/(capture|void|refunds)");

    private record Answer(int status, Map<String, Object> body) {
    }

    private record Stored(String status, Answer answer, String request) {
    }

    private static final class Charge {
        private String objectId;
        private long amount;
        private long refunded;
        private String status;
        private Instant captureBy;
    }

    private final Map<String, Stored> operations = new HashMap<>();
    private final Map<String, String> succeededScopes = new HashMap<>();
    private final Set<String> tombstones = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Charge> charges = new LinkedHashMap<>();
    private final Map<String, Scenario> scenarios = new ConcurrentHashMap<>();
    private final Map<String, Answer> forced = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> performed = new CopyOnWriteArrayList<>();
    private volatile boolean down;
    private volatile Consumer<String> beforeApply = key -> {
    };
    private volatile Consumer<String> beforeAnswer = key -> {
    };
    private final HttpServer server;

    public StubCardGateway() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 200);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public synchronized void reset() {
        operations.clear();
        succeededScopes.clear();
        tombstones.clear();
        charges.clear();
        scenarios.clear();
        forced.clear();
        requests.clear();
        performed.clear();
        down = false;
        beforeApply = key -> {
        };
        beforeAnswer = key -> {
        };
    }

    /** The scenario of one operation: authorize, capture, void or refund. */
    public void scenario(String operation, Scenario scenario) {
        scenarios.put(operation, scenario);
    }

    /** Every request is dropped without an answer, as if the gateway were unreachable. */
    public void down(boolean value) {
        down = value;
    }

    /** Every call of the operation (a path suffix such as {@code capture}) gets this answer. */
    public void answer(String operation, int status, Map<String, Object> body) {
        forced.put(operation, new Answer(status, body));
    }

    /** Runs before an operation is looked at; a test holds a request in flight with it. */
    public void beforeApply(Consumer<String> hook) {
        beforeApply = hook;
    }

    /** Runs after the effect, before the answer is sent. */
    public void beforeAnswer(Consumer<String> hook) {
        beforeAnswer = hook;
    }

    /** Every request: {@code METHOD path key}. */
    public List<String> requests() {
        return List.copyOf(requests);
    }

    /** The keys whose effect happened. */
    public List<String> performed() {
        return List.copyOf(performed);
    }

    public long performed(String operation) {
        return performed.stream().filter(key -> key.contains(":" + operation + ":")).count();
    }

    public boolean tombstoned(String scope) {
        return tombstones.contains(scope);
    }

    public synchronized List<String> chargeStatuses(UUID objectId) {
        List<String> statuses = new ArrayList<>();
        charges.values().stream().filter(c -> c.objectId.equals(objectId.toString()))
                .forEach(c -> statuses.add(c.status));
        return statuses;
    }

    /** What was refunded to the cards of this object. */
    public synchronized long refundedMinor(UUID objectId) {
        return charges.values().stream().filter(c -> c.objectId.equals(objectId.toString()))
                .mapToLong(c -> c.refunded).sum();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
        requests.add(method + " " + path + (key == null ? "" : " " + key));
        try (exchange) {
            if (down) {
                return; // closed with no answer
            }
            if (!SERVICE_KEY.equals(exchange.getRequestHeaders().getFirst("X-Sim-Service-Key"))) {
                send(exchange, error(401, "UNAUTHORIZED"));
                return;
            }
            send(exchange, route(method, path, key, body));
        }
    }

    private static void send(HttpExchange exchange, Answer answer) throws IOException {
        byte[] bytes = JSON.writeValueAsString(answer.body()).getBytes(UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(answer.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Answer route(String method, String path, String key, String body) {
        Matcher byKey = BY_KEY.matcher(path);
        if (byKey.matches()) {
            String suffix = byKey.group(2) == null ? "operation" : "resolve";
            if (forced.containsKey(suffix)) {
                return forced.get(suffix);
            }
            beforeApply.accept(byKey.group(1));
            return byKey.group(2) == null ? lookup(byKey.group(1)) : resolve(byKey.group(1));
        }
        Matcher action = CHARGE_ACTION.matcher(path);
        if (!"POST".equals(method) || (!path.equals("/v1/charges") && !action.matches())) {
            return error(404, "NOT_FOUND");
        }
        String operation = path.equals("/v1/charges") ? "authorize"
                : action.group(2).equals("refunds") ? "refund" : action.group(2);
        if (forced.containsKey(operation)) {
            return forced.get(operation);
        }
        Matcher parts = KEY.matcher(key == null ? "" : key);
        if (!parts.matches()) {
            return error(400, "INVALID_IDEMPOTENCY_KEY");
        }
        beforeApply.accept(key);
        Scenario scenario = scenarios.getOrDefault(operation, Scenario.SUCCESS);
        if (scenario == Scenario.TIMEOUT_NOT_APPLIED) {
            stall();
            return error(504, "SIM_TIMEOUT");
        }
        if (scenario == Scenario.ERROR_500_NOT_APPLIED) {
            return error(500, "SIM_ERROR");
        }
        JsonNode request = body.isEmpty() ? JSON.createObjectNode() : JSON.readTree(body);
        UUID chargeId = action.matches() ? UUID.fromString(action.group(1)) : null;
        String scope = parts.group(1) + ":" + parts.group(2);
        Answer answer;
        boolean ran;
        synchronized (this) {
            int before = operations.size();
            answer = once(key, scope, parts.group(1), parts.group(2), chargeId, request, scenario);
            ran = operations.size() > before;
        }
        beforeAnswer.accept(key);
        if (ran && scenario == Scenario.TIMEOUT_APPLIED) {
            stall();
            return error(504, "SIM_TIMEOUT");
        }
        if (ran && (scenario == Scenario.ERROR_500_APPLIED || scenario == Scenario.UNKNOWN_THEN_SUCCESS)) {
            return error(500, "SIM_ERROR");
        }
        return answer;
    }

    private Answer once(String key, String scope, String objectId, String operation, UUID chargeId,
                        JsonNode request, Scenario scenario) {
        String description = switch (operation) {
            case "authorize" -> request.path("amountMinor").asLong() + " " + request.path("currency").asString("");
            case "refund", "void-refund" -> chargeId + " " + request.path("amountMinor").asLong();
            default -> String.valueOf(chargeId);
        };
        Charge charge = chargeId == null ? null : charges.get(chargeId);
        if (chargeId != null && charge == null) {
            return error(404, "NOT_FOUND");
        }
        if (charge != null && !operation.equals("refund") && !charge.objectId.equals(objectId)) {
            return error(422, "KEY_MISMATCH");
        }
        Stored prior = operations.containsKey(key) ? operations.get(key) : operations.get(succeededScopes.get(scope));
        if (prior != null) {
            return prior.request().equals(description) ? prior.answer() : error(409, "IDEMPOTENCY_CONFLICT");
        }
        if (tombstones.contains(scope)) {
            return error(409, "KEY_TOMBSTONED");
        }
        boolean declines = scenario == Scenario.DECLINE || scenario == Scenario.INSUFFICIENT_FUNDS;
        String declineCode = scenario == Scenario.DECLINE ? "DECLINED" : "INSUFFICIENT_FUNDS";
        Stored outcome;
        if (operation.equals("authorize")) {
            UUID id = UUID.randomUUID();
            Charge created = new Charge();
            created.objectId = objectId;
            created.amount = request.path("amountMinor").asLong();
            created.captureBy = Instant.parse(request.path("captureBy").asString(""));
            created.status = declines ? "DECLINED" : "AUTHORIZED";
            charges.put(id, created);
            Map<String, Object> answer = new LinkedHashMap<>(Map.of("chargeId", id.toString(),
                    "status", created.status));
            if (declines) {
                answer.put("declineCode", declineCode);
            }
            outcome = new Stored(declines ? "REFUSED" : "SUCCEEDED", new Answer(200, answer), description);
        } else if (declines) {
            outcome = refused(409, declineCode, description);
        } else if (operation.equals("capture")) {
            if (!charge.status.equals("AUTHORIZED")) {
                outcome = refused(409, "NOT_AUTHORIZED", description);
            } else if (Instant.now().isAfter(charge.captureBy)) {
                outcome = refused(409, "CAPTURE_DEADLINE_PASSED", description);
            } else {
                charge.status = "CAPTURED";
                outcome = succeeded(chargeId, "status", "CAPTURED", description);
            }
        } else if (operation.equals("void")) {
            if (charge.status.equals("AUTHORIZED") || (charge.status.equals("CAPTURED") && charge.refunded == 0)) {
                charge.status = "VOIDED";
                outcome = succeeded(chargeId, "status", "VOIDED", description);
            } else {
                outcome = refused(409, "NOT_VOIDABLE", description);
            }
        } else {
            long amount = request.path("amountMinor").asLong();
            if (!charge.status.equals("CAPTURED")) {
                outcome = refused(409, "NOT_CAPTURED", description);
            } else if (amount > charge.amount - charge.refunded) {
                outcome = refused(409, "REFUND_EXCEEDS_CHARGE", description);
            } else {
                charge.refunded += amount;
                outcome = succeeded(chargeId, "refundedMinor", charge.refunded, description);
            }
        }
        operations.put(key, outcome);
        if (outcome.status().equals("SUCCEEDED")) {
            succeededScopes.put(scope, key);
            performed.add(key);
        }
        return outcome.answer();
    }

    private synchronized Answer lookup(String key) {
        Stored stored = operations.get(key);
        if (stored != null) {
            return view(key, stored);
        }
        return tombstones.contains(scope(key)) ? tombstone(key) : error(404, "NOT_FOUND");
    }

    private synchronized Answer resolve(String key) {
        String success = succeededScopes.get(scope(key));
        Stored stored = success != null ? operations.get(success) : operations.get(key);
        if (stored != null) {
            return view(success != null ? success : key, stored);
        }
        tombstones.add(scope(key));
        return tombstone(key);
    }

    private static Answer view(String key, Stored stored) {
        return new Answer(200, Map.of("key", key, "status", stored.status(),
                "httpStatus", stored.answer().status(), "response", stored.answer().body()));
    }

    private static Answer tombstone(String key) {
        return new Answer(200, Map.of("key", key, "status", "TOMBSTONED", "httpStatus", 409,
                "response", Map.of("code", "KEY_TOMBSTONED", "message", "never applied")));
    }

    private static String scope(String key) {
        return key.substring(0, key.lastIndexOf(':'));
    }

    private static Stored succeeded(UUID chargeId, String field, Object value, String request) {
        return new Stored("SUCCEEDED",
                new Answer(200, Map.of("chargeId", chargeId.toString(), field, value)), request);
    }

    private static Stored refused(int status, String code, String request) {
        return new Stored("REFUSED", error(status, code), request);
    }

    private static Answer error(int status, String code) {
        return new Answer(status, Map.of("code", code, "message", code));
    }

    private static void stall() {
        try {
            Thread.sleep(STALL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
