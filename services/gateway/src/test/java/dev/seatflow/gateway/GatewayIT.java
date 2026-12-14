package dev.seatflow.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.WebsocketServerSpec;

/** The whole gateway against stub services and a real Redis. */
@ExtendWith(OutputCaptureExtension.class)
class GatewayIT {

    record Seen(String service, String method, String uri, String authorization, String correlationId,
            String origin, String idempotencyKey, String admission, String protocols) {}

    static final List<Seen> SEEN = new CopyOnWriteArrayList<>();
    static final AtomicInteger OPEN_FEEDS = new AtomicInteger();
    static final List<DisposableServer> STUBS = new ArrayList<>();
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static final String SITE = "http://localhost:5173";
    static final String CONSOLE = "http://localhost:5174";
    static TestIssuer issuer;
    static ConfigurableApplicationContext app;
    // closed with the others at the end: closing a context disposes Reactor Netty's JVM-wide event loops
    static ConfigurableApplicationContext noRedis;

    static String stub(String name) {
        DisposableServer server = HttpServer.create().host("127.0.0.1").port(0).route(routes -> routes
                // as Seat does with a slow client
                .ws("/v1/shows/kick/feed", (in, out) -> out.sendString(Mono.just("{}"))
                        .then(out.sendClose(1013, "too slow")),
                        WebsocketServerSpec.builder().protocols("seatflow.feed.v1").build())
                .ws("/v1/shows/{id}/feed", (in, out) -> {
                    SEEN.add(seen(name, "WS", "/feed", in.headers()::get));
                    OPEN_FEEDS.incrementAndGet();
                    in.withConnection(c -> c.onDispose(OPEN_FEEDS::decrementAndGet));
                    return out.sendString(Mono.just("{\"feedVersion\":1}"))
                            .then(out.sendObject(new PingWebSocketFrame()).then())
                            .then(in.receive().then());
                }, WebsocketServerSpec.builder().protocols("seatflow.feed.v1").build())
                .route(request -> true, (request, response) -> {
                    SEEN.add(seen(name, request.method().name(), request.uri(), request.requestHeaders()::get));
                    // as the Java services do: they echo the correlation id
                    String id = request.requestHeaders().get("X-Correlation-Id");
                    if (id != null) {
                        response.header("X-Correlation-Id", id);
                    }
                    return response.sendString(Mono.just(name));
                })).bindNow();
        STUBS.add(server);
        return "http://127.0.0.1:" + server.port();
    }

    private static Seen seen(String service, String method, String uri,
            java.util.function.Function<String, String> header) {
        return new Seen(service, method, uri, header.apply("Authorization"), header.apply("X-Correlation-Id"),
                header.apply("Origin"), header.apply("Idempotency-Key"), header.apply("X-Admission-Token"),
                header.apply("Sec-WebSocket-Protocol"));
    }

    static ConfigurableApplicationContext start(int redisPort) {
        List<String> args = new ArrayList<>(List.of(issuer.arguments()));
        args.addAll(List.of("--server.port=0", "--REDIS_HOST=" + REDIS.getHost(), "--REDIS_PORT=" + redisPort,
                "--CATALOG_URL=" + stub("catalog"), "--SEAT_URL=" + stub("seat"),
                "--WAITING_ROOM_URL=" + stub("waiting-room"), "--BOOKING_URL=" + stub("booking"),
                "--AUDIT_URL=" + stub("audit"), "--PAYMENT_URL=" + stub("payment")));
        return new SpringApplicationBuilder(GatewayApplication.class).run(args.toArray(String[]::new));
    }

    @BeforeAll
    static void up() throws Exception {
        REDIS.start();
        issuer = new TestIssuer();
        app = start(REDIS.getMappedPort(6379));
    }

    @AfterAll
    static void down() {
        if (noRedis != null) {
            noRedis.close();
        }
        app.close();
        STUBS.forEach(DisposableServer::disposeNow);
        issuer.close();
        REDIS.stop();
    }

    static String port(ConfigurableApplicationContext context) {
        return context.getEnvironment().getProperty("local.server.port");
    }

    static HttpResponse<String> send(ConfigurableApplicationContext context, String method, String path,
            String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(context) + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            request.headers(headers);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String bearer(String subject) throws Exception {
        return "Bearer " + issuer.token(subject);
    }

    @Test
    void routesEachPathToItsServiceAndPassesTheHeadersOn() throws Exception {
        String bearer = bearer("u-route");
        for (String[] c : new String[][] {
            {"GET", "/v1/movies", "catalog"}, {"GET", "/v1/movies/m1", "catalog"}, {"GET", "/v1/shows", "catalog"},
            {"GET", "/v1/shows/s1", "catalog"}, {"GET", "/v1/cities", "catalog"},
            {"GET", "/v1/shows/s1/seats", "seat"}, {"POST", "/v1/shows/s1/holds", "seat"},
            {"POST", "/v1/shows/s1/holds/h1/renew", "seat"}, {"DELETE", "/v1/shows/s1/holds/h1", "seat"},
            {"POST", "/v1/shows/s1/queue", "waiting-room"}, {"GET", "/v1/shows/s1/queue/me", "waiting-room"},
            {"GET", "/v1/bookings", "booking"}, {"GET", "/v1/bookings/b1/tickets", "booking"},
            {"POST", "/v1/bookings/b1/pay", "booking"}}) {
            var response = send(app, c[0], c[1], "Authorization", bearer);
            assertThat(response.body()).as(c[0] + " " + c[1]).isEqualTo(c[2]);
        }
        send(app, "POST", "/v1/bookings?x=1", "Authorization", bearer, "X-Correlation-Id", "cid-pass",
                "Idempotency-Key", "key-1", "X-Admission-Token", "adm-1", "Origin", SITE);
        assertThat(SEEN).contains(new Seen("booking", "POST", "/v1/bookings?x=1", bearer, "cid-pass", SITE, "key-1",
                "adm-1", null));
    }

    @Test
    void keepsASafeCorrelationIdOnceAndReplacesAnUnsafeOne(CapturedOutput output) throws Exception {
        String bearer = bearer("u-cid");
        var kept = send(app, "GET", "/v1/bookings", "Authorization", bearer, "X-Correlation-Id", "cid-keep");
        assertThat(kept.headers().allValues("X-Correlation-Id")).containsExactly("cid-keep");
        var replaced = send(app, "GET", "/v1/bookings", "Authorization", bearer, "X-Correlation-Id", "no spaces!");
        String id = replaced.headers().firstValue("X-Correlation-Id").orElseThrow();
        assertThat(id).matches("[0-9a-f-]{36}");
        assertThat(SEEN).anySatisfy(s -> assertThat(s.correlationId()).isEqualTo(id));
        // one structured line per request: ids and route id, never the path or the token
        send(app, "GET", "/v1/bookings/secret-booking", "Authorization", bearer, "X-Correlation-Id", "cid-log",
                "traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01");
        await(() -> output.getOut().contains("cid-log"));
        String line = output.getOut().lines().filter(l -> l.contains("cid-log")).findFirst().orElseThrow();
        assertThat(line).contains("\"service\":\"gateway\"", "\"route\":\"checkout\"", "\"method\":\"GET\"",
                "\"status\":200", "\"traceId\":\"0af7651916cd43dd8448eb211c80319c\"")
                .doesNotContain("secret-booking", bearer.substring(7));
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) {
            Thread.sleep(20);
        }
    }

    @Test
    void browsingIsOpenAndEverythingElseNeedsAValidToken() throws Exception {
        assertThat(send(app, "GET", "/v1/movies").statusCode()).isEqualTo(200);
        assertThat(send(app, "HEAD", "/v1/shows/s1").statusCode()).isEqualTo(200);
        assertThat(send(app, "GET", "/v1/shows/s1/seats").statusCode()).isEqualTo(401);
        assertThat(send(app, "POST", "/v1/shows/s1/holds").statusCode()).isEqualTo(401);
        assertThat(send(app, "POST", "/v1/movies").statusCode()).isEqualTo(401);
        var refused = send(app, "GET", "/v1/bookings", "Origin", SITE);
        assertThat(refused.statusCode()).isEqualTo(401);
        assertThat(refused.body()).isEqualTo("{\"code\":\"UNAUTHORIZED\",\"message\":\"missing or invalid token\"}");
        // the site can read the answer
        assertThat(refused.headers().firstValue("Access-Control-Allow-Origin")).contains(SITE);
        String wrongAudience = issuer.token("u", "other", Instant.now().plusSeconds(60));
        String expired = issuer.token("u", "seatflow-api", Instant.now().minusSeconds(120));
        for (String token : List.of(wrongAudience, expired, "junk")) {
            assertThat(send(app, "GET", "/v1/bookings", "Authorization", "Bearer " + token).statusCode())
                    .isEqualTo(401);
        }
    }

    @Test
    void theSubprotocolTokenCountsOnTheFeedRouteOnly() throws Exception {
        var response = send(app, "GET", "/v1/shows/s1/seats", "Sec-WebSocket-Protocol",
                "seatflow.feed.v1, bearer." + issuer.token("u-sub"));
        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void internalAdminAndProviderPathsAreNotRouted() throws Exception {
        String bearer = bearer("u-internal");
        for (String path : List.of("/internal/v1/reservations", "/admin/v1/policies", "/v1/provider/webhooks",
                "/actuator/env", "/v1/bookings/")) {
            int expected = path.equals("/v1/bookings/") ? 200 : 404;
            assertThat(send(app, "GET", path, "Authorization", bearer).statusCode()).as(path).isEqualTo(expected);
        }
    }

    @Test
    void adminPathsNeedATokenAndGoToTheOwningService() throws Exception {
        String bearer = bearer("u-admin");
        for (String[] c : new String[][] {
            {"GET", "/v1/movies", "catalog"}, {"GET", "/admin/v1/audit/events?showId=s1", "audit"},
            {"GET", "/admin/v1/audit/bookings/b1/timeline", "audit"}, {"GET", "/admin/v1/refunds/escalated", "payment"},
            {"POST", "/admin/v1/refunds/r1/retry", "payment"}, {"GET", "/admin/v1/refund-policies/active", "payment"},
            {"POST", "/admin/v1/refund-policies", "payment"}, {"GET", "/admin/v1/catalog/screens", "catalog"},
            {"POST", "/admin/v1/catalog/shows", "catalog"}}) {
            assertThat(send(app, c[0], c[1], "Authorization", bearer).body()).as(c[0] + " " + c[1]).isEqualTo(c[2]);
        }
        assertThat(send(app, "GET", "/admin/v1/refunds/escalated").statusCode()).isEqualTo(401);
        assertThat(send(app, "GET", "/admin/v1/other", "Authorization", bearer).statusCode()).isEqualTo(404);
        var preflight = send(app, "OPTIONS", "/admin/v1/refund-policies", "Origin", CONSOLE,
                "Access-Control-Request-Method", "POST", "Access-Control-Request-Headers",
                "authorization,idempotency-key,content-type");
        assertThat(preflight.statusCode()).isEqualTo(200);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin")).contains(CONSOLE);
    }

    @Test
    void pathsThatCouldEscapeARouteAreRefused() throws Exception {
        String bearer = bearer("u-escape");
        int before = SEEN.size();
        for (String path : List.of("/v1/bookings/../../internal/v1/reservations",
                "/v1/bookings/%2e%2e/%2e%2e/internal/v1/reservations",
                "/v1/bookings/..%2F..%2Finternal%2Fv1%2Freservations",
                "/v1/shows/..;/internal", "/v1/bookings//internal", "/v1/movies/%2e%2e/%2e%2e/internal/v1/x")) {
            assertThat(rawStatus(path, bearer)).as(path).isIn(400, 404);
        }
        assertThat(SEEN).hasSize(before);
    }

    /** A request line exactly as written: HTTP clients tidy paths up. */
    private static int rawStatus(String path, String bearer) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", Integer.parseInt(port(app)))) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: " + bearer
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            String status = new BufferedReader(new InputStreamReader(socket.getInputStream())).readLine();
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    @Test
    void answersPreflightForTheSiteOnly() throws Exception {
        for (String path : List.of("/v1/bookings", "/v1/shows/s1/holds", "/v1/shows/s1/queue/me", "/v1/movies")) {
            var allowed = send(app, "OPTIONS", path, "Origin", SITE, "Access-Control-Request-Method", "DELETE",
                    "Access-Control-Request-Headers",
                    "authorization,idempotency-key,content-type,x-admission-token,x-correlation-id");
            assertThat(allowed.statusCode()).as(path).isEqualTo(200);
            assertThat(allowed.headers().firstValue("Access-Control-Allow-Origin")).contains(SITE);
            assertThat(allowed.headers().firstValue("Access-Control-Allow-Headers").orElse(""))
                    .containsIgnoringCase("x-admission-token").containsIgnoringCase("idempotency-key");
        }
        var refused = send(app, "OPTIONS", "/v1/bookings", "Origin", "http://evil.test",
                "Access-Control-Request-Method", "POST");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        var answer = send(app, "GET", "/v1/bookings", "Authorization", bearer("u-cors"), "Origin", SITE);
        assertThat(answer.headers().allValues("Access-Control-Allow-Origin")).containsExactly(SITE);
        assertThat(answer.headers().firstValue("Access-Control-Expose-Headers").orElse(""))
                .contains("X-Correlation-Id", "Retry-After");
    }

    @Test
    void limitsEachCallerAndEachRouteSeparately() throws Exception {
        String bearer = bearer("u-flood");
        List<Integer> codes = new ArrayList<>();
        HttpResponse<String> limited = null;
        for (int i = 0; i < 40; i++) {
            var response = send(app, "POST", "/v1/shows/s1/holds", "Authorization", bearer, "Origin", SITE);
            codes.add(response.statusCode());
            if (response.statusCode() == 429) {
                limited = response;
            }
        }
        assertThat(codes).startsWith(200, 200, 200, 200, 200, 200, 200, 200, 200, 200).contains(429);
        assertThat(limited.body()).isEmpty();
        assertThat(limited.headers().firstValue("Access-Control-Allow-Origin")).contains(SITE);
        assertThat(send(app, "POST", "/v1/shows/s1/holds", "Authorization", bearer("u-other")).statusCode())
                .isEqualTo(200);
        // the same caller's bucket for another route is untouched
        assertThat(send(app, "GET", "/v1/shows/s1/seats", "Authorization", bearer).statusCode()).isEqualTo(200);
    }

    @Test
    void theLiveFeedTakesItsTokenFromTheSubprotocol() throws Exception {
        URI uri = URI.create("ws://127.0.0.1:" + port(app) + "/v1/shows/s1/feed");
        String token = issuer.token("u-feed");
        CompletableFuture<String> first = new CompletableFuture<>();
        WebSocket socket = HTTP.newWebSocketBuilder()
                .header("Origin", SITE)
                .subprotocols("seatflow.feed.v1", "bearer." + token)
                .buildAsync(uri, new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        first.complete(data.toString());
                        return null;
                    }
                }).get(10, TimeUnit.SECONDS);
        assertThat(socket.getSubprotocol()).isEqualTo("seatflow.feed.v1");
        assertThat(first.get(10, TimeUnit.SECONDS)).contains("feedVersion");
        // Seat authenticates again and checks the origin itself, so both must reach it
        assertThat(SEEN).filteredOn(s -> s.method().equals("WS")).anySatisfy(s -> {
            assertThat(s.protocols()).contains("seatflow.feed.v1", "bearer." + token);
            assertThat(s.origin()).isEqualTo(SITE);
        });
        socket.abort();
        assertThatThrownBy(() -> HTTP.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {})
                .get(10, TimeUnit.SECONDS)).hasMessageContaining("WebSocket");
        assertThatThrownBy(() -> HTTP.newWebSocketBuilder().header("Origin", "http://evil.test")
                .subprotocols("seatflow.feed.v1", "bearer." + token)
                .buildAsync(uri, new WebSocket.Listener() {}).get(10, TimeUnit.SECONDS))
                .hasMessageContaining("WebSocket");
    }

    @Test
    void theLiveFeedPassesPingsAndClosesOnAndLeavesNoSocketBehind() throws Exception {
        String token = issuer.token("u-feed-life");
        CompletableFuture<Void> pinged = new CompletableFuture<>();
        WebSocket socket = feed("s1", token, new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
                pinged.complete(null);
                ws.request(1);
                return null;
            }
        });
        pinged.get(5, TimeUnit.SECONDS);
        assertThat(OPEN_FEEDS.get()).isPositive();
        // Seat caps sockets per user, so a closed browser socket must close Seat's too
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
        await(() -> OPEN_FEEDS.get() == 0);
        assertThat(OPEN_FEEDS.get()).isZero();

        CompletableFuture<Integer> closed = new CompletableFuture<>();
        feed("kick", token, new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                closed.complete(statusCode);
                return null;
            }
        });
        // Gateway 5.0 turns codes above 1011, Seat's 1013 included, into 1002: the site reconnects on any close
        assertThat(closed.get(5, TimeUnit.SECONDS)).isEqualTo(1002);
    }

    private static WebSocket feed(String show, String token, WebSocket.Listener listener) throws Exception {
        return HTTP.newWebSocketBuilder()
                .header("Origin", SITE)
                .subprotocols("seatflow.feed.v1", "bearer." + token)
                .buildAsync(URI.create("ws://127.0.0.1:" + port(app) + "/v1/shows/" + show + "/feed"), listener)
                .get(10, TimeUnit.SECONDS);
    }

    @Test
    void healthAndMetricsAreServed() throws Exception {
        assertThat(send(app, "GET", "/actuator/health/readiness").statusCode()).isEqualTo(200);
        assertThat(send(app, "GET", "/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(send(app, "GET", "/actuator/prometheus").body()).contains("jvm_memory_used_bytes");
    }

    @Test
    void aRedisOutageDoesNotBlockRequests() throws Exception {
        noRedis = start(1);
        assertThat(send(noRedis, "GET", "/v1/movies").statusCode()).isEqualTo(200);
        assertThat(send(noRedis, "GET", "/actuator/health/readiness").statusCode()).isEqualTo(200);
    }
}
