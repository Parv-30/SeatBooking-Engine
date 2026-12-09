package dev.seatflow.payment.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The Ledger provider as the contract fixtures describe it ({@code tests/contracts/provider/*.json}). A fixture
 * says what the provider answers; which fixture answers a route is told to the stub, because several share one
 * request (README of the folder). The stub echoes the caller's reference, replaces {@code "<any>"} text, and
 * checks the bearer key, so a test proves the key reached the provider. It can be stopped and restarted on the
 * same port (a provider outage) and made slow (a read timeout).
 */
public final class StubProvider implements AutoCloseable {

    public static final String API_KEY = "sk_test_it_only_key";
    private static final Path FIXTURES = Path.of("../../tests/contracts/provider");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** One request the stub received. */
    public record Call(String method, String path, Map<String, String> headers, String body) {
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<String, Deque<Reply>> routes = new LinkedHashMap<>();
    private volatile long delayMillis;
    private volatile long stallBodyMillis;
    private volatile Runnable onCreate;
    private HttpServer server;
    private int port;

    private record Reply(int status, String body) {
    }

    public static StubProvider start() throws IOException {
        StubProvider stub = new StubProvider();
        stub.listen(0);
        return stub;
    }

    private void listen(int wanted) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", wanted), 0);
        server.createContext("/", this::handle);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        port = server.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    /** The provider goes away: connections are refused. */
    public void down() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    /** The provider comes back on the same address. */
    public void up() throws IOException {
        if (server == null) {
            listen(port);
        }
    }

    /** Every answer takes this long (a provider that is slow past the client's read timeout). */
    public void delay(long millis) {
        this.delayMillis = millis;
    }

    /** Headers and the first bytes arrive, then the body stalls for this long (a provider that stops mid-answer). */
    public void stallBody(long millis) {
        this.stallBodyMillis = millis;
    }

    /** Runs while a create request is being answered (a concurrent change at the worst moment). */
    public void onCreate(Runnable action) {
        this.onCreate = action;
    }

    /** Answers of {@code POST /v1/payments}, in order; the last one repeats. */
    public synchronized void create(String... fixtures) {
        script("create", fixtures);
    }

    /** Answers of {@code GET /v1/payments/by-reference/{ref}}. */
    public synchronized void byReference(String... fixtures) {
        script("by-reference", fixtures);
    }

    /** Answers of {@code POST /v1/payments/by-reference/{ref}/resolve}. */
    public synchronized void resolve(String... fixtures) {
        script("resolve", fixtures);
    }

    /** A raw answer, for cases no fixture covers (a status with a body of the test's choosing). */
    public synchronized void raw(String route, int status, String body) {
        routes.put(route, new ArrayDeque<>(List.of(new Reply(status, body))));
    }

    private void script(String route, String[] fixtures) {
        Deque<Reply> queue = new ArrayDeque<>();
        for (String name : fixtures) {
            queue.add(fixture(name));
        }
        routes.put(route, queue);
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    public List<Call> calls(String method, String pathPrefix) {
        List<Call> out = new ArrayList<>();
        for (Call call : calls) {
            if (call.method().equals(method) && call.path().startsWith(pathPrefix)) {
                out.add(call);
            }
        }
        return out;
    }

    /** Charges received (POST /v1/payments). */
    public List<Call> creates() {
        List<Call> out = new ArrayList<>();
        for (Call call : calls) {
            if (call.method().equals("POST") && call.path().equals("/v1/payments")) {
                out.add(call);
            }
        }
        return out;
    }

    public void forget() {
        calls.clear();
    }

    private static Reply fixture(String name) {
        try {
            JsonNode node = JSON.readTree(Files.readString(FIXTURES.resolve(name + ".json")));
            JsonNode response = node.get("response");
            return new Reply(response.get("status").asInt(), response.get("body").toString());
        } catch (IOException e) {
            throw new IllegalStateException("fixture " + name, e);
        }
    }

    private synchronized Reply next(String route) {
        Deque<Reply> queue = routes.get(route);
        if (queue == null || queue.isEmpty()) {
            return new Reply(500, "{\"code\":\"STUB_UNSCRIPTED\",\"message\":\"no fixture for " + route + "\"}");
        }
        return queue.size() > 1 ? queue.poll() : queue.peek();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        Map<String, String> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.get(0)));
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        calls.add(new Call(method, path, headers, body));
        try {
            if (delayMillis > 0) {
                Thread.sleep(delayMillis);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String reference = null;
        Reply reply;
        if (!("Bearer " + API_KEY).equals(headers.get("authorization"))) {
            reply = fixture("create-bad-key");
        } else if (method.equals("POST") && path.equals("/v1/payments")) {
            if (!headers.containsKey("idempotency-key")) {
                reply = new Reply(400, "{\"code\":\"INVALID_REQUEST\",\"message\":\"Idempotency-Key required\"}");
            } else {
                reference = JSON.readTree(body).path("reference").asText(null);
                Runnable hook = onCreate;
                if (hook != null) {
                    hook.run();
                }
                reply = next("create");
            }
        } else if (method.equals("GET") && path.startsWith("/v1/payments/by-reference/")) {
            reference = path.substring("/v1/payments/by-reference/".length());
            reply = next("by-reference");
        } else if (method.equals("POST") && path.startsWith("/v1/payments/by-reference/") && path.endsWith("/resolve")) {
            if (!headers.containsKey("idempotency-key")) {
                reply = new Reply(400, "{\"code\":\"INVALID_REQUEST\",\"message\":\"Idempotency-Key required\"}");
            } else {
                reference = path.substring("/v1/payments/by-reference/".length(), path.length() - "/resolve".length());
                reply = next("resolve");
            }
        } else {
            reply = new Reply(404, "{\"code\":\"NOT_FOUND\",\"message\":\"no route\"}");
        }
        byte[] out = render(reply.body(), reference).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (stallBodyMillis > 0 && out.length > 4) {
            exchange.sendResponseHeaders(reply.status(), out.length);
            exchange.getResponseBody().write(out, 0, 4);
            exchange.getResponseBody().flush();
            try {
                Thread.sleep(stallBodyMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(reply.status(), out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
            exchange.getResponseBody().write(out);
        }
        exchange.close();
    }

    /** The reference every fixture uses; only this example is replaced by the caller's, any other is kept as written. */
    public static final String EXAMPLE_REFERENCE = "b0000000-0000-4000-8000-000000000001";

    /** Replaces the fixtures' example reference by the caller's and fills the {@code "<any>"} placeholders. */
    private static String render(String body, String reference) throws IOException {
        JsonNode node = JSON.readTree(body);
        if (node instanceof ObjectNode object) {
            if (reference != null && EXAMPLE_REFERENCE.equals(object.path("reference").asText(null))) {
                object.put("reference", reference);
            }
            object.fieldNames().forEachRemaining(name -> {
                if ("<any>".equals(object.get(name).asText())) {
                    object.put(name, "ANY");
                }
            });
        }
        return node.toString();
    }

    @Override
    public void close() {
        down();
    }
}
