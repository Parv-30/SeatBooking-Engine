package dev.seatflow.platform.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** RFC 0002 F25, against a real token endpoint over HTTP. */
@ExtendWith(OutputCaptureExtension.class)
class ServiceTokenIT {

    private static final String SECRET = "s3cret value:with/odd+chars";

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-07T10:00:00Z");
        private volatile boolean failOnce;

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            if (failOnce) {
                failOnce = false;
                throw new AssertionError("an Error during a refresh");
            }
            return now;
        }
    }

    private final AtomicInteger requests = new AtomicInteger();
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final MutableClock clock = new MutableClock();
    private volatile int status = 200;
    private volatile long delayMillis;
    private volatile boolean stallBody;
    private HttpServer server;
    private ExecutorService serverThreads;
    private ServiceTokenProvider provider;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        server.setExecutor(serverThreads);
        server.createContext("/token", exchange -> {
            int n = requests.incrementAndGet();
            received.add(exchange.getRequestHeaders().getFirst("Authorization"));
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"access_token\":\"token-" + n + "\",\"expires_in\":300}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            if (stallBody) {
                exchange.getResponseBody().write(body, 0, 1);
                exchange.getResponseBody().flush();
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        provider = new ServiceTokenProvider(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/token"),
                "seatflow-booking", SECRET, Duration.ofSeconds(2), Duration.ofSeconds(2), clock);
    }

    @AfterEach
    void stop() {
        server.stop(0);
        serverThreads.shutdownNow();
    }

    @Test
    void sendsAClientCredentialsGrantAndCaches() {
        assertThat(provider.token()).isEqualTo("token-1");
        assertThat(provider.token()).isEqualTo("token-1");
        assertThat(requests).hasValue(1);
        assertThat(received.get(1)).isEqualTo("grant_type=client_credentials");
        String basic = new String(Base64.getDecoder().decode(received.get(0).substring(6)), StandardCharsets.UTF_8);
        String[] parts = basic.split(":", 2);
        assertThat(parts[0]).isEqualTo("seatflow-booking");
        assertThat(URLDecoder.decode(parts[1], StandardCharsets.UTF_8)).isEqualTo(SECRET);
    }

    @Test
    void refreshesThirtySecondsBeforeExpiry() {
        provider.token();
        clock.advance(Duration.ofSeconds(269));
        assertThat(provider.token()).isEqualTo("token-1");
        clock.advance(Duration.ofSeconds(2));
        assertThat(provider.token()).isEqualTo("token-2");
    }

    @Test
    void twentyConcurrentCallersMakeOneRequest() throws Exception {
        delayMillis = 300;
        try (var pool = Executors.newFixedThreadPool(20)) {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                results.add(pool.submit(provider::token));
            }
            for (Future<String> result : results) {
                assertThat(result.get()).isEqualTo("token-1");
            }
        }
        assertThat(requests).hasValue(1);
    }

    @Test
    void endpointDownReturnsAStillValidCachedToken() {
        provider.token();
        clock.advance(Duration.ofSeconds(280));
        status = 503;
        assertThat(provider.token()).isEqualTo("token-1");
        assertThat(requests).hasValue(2);
    }

    @Test
    void endpointDownWithoutAValidTokenFailsRetryablyAndRecovers(CapturedOutput output) {
        status = 503;
        assertThatThrownBy(provider::token)
                .isInstanceOf(TokenUnavailableException.class)
                .hasMessageNotContaining(SECRET);
        status = 200;
        assertThat(provider.token()).startsWith("token-");

        clock.advance(Duration.ofHours(1)); // expired: no longer served
        status = 500;
        assertThatThrownBy(provider::token).isInstanceOf(TokenUnavailableException.class);
        assertThat(output.getAll()).doesNotContain(SECRET, "token-2");
    }

    @Test
    void aSlowEndpointIsCutOffByTheReadTimeout() {
        delayMillis = 5_000;
        long start = System.nanoTime();
        assertThatThrownBy(provider::token).isInstanceOf(TokenUnavailableException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    /** The headers arrive, the body never does. */
    @Test
    void aStalledBodyDoesNotBlockCallers() throws Exception {
        stallBody = true;
        var pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<String>> callers = List.of(pool.submit(provider::token), pool.submit(provider::token));
            for (Future<String> caller : callers) {
                assertThatThrownBy(() -> caller.get(8, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(TokenUnavailableException.class);
            }
            stallBody = false;
            assertThat(provider.token()).startsWith("token-");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anErrorDuringARefreshDoesNotWedgeTheProvider() {
        clock.failOnce = true;
        assertThatThrownBy(provider::token).isInstanceOf(AssertionError.class);
        assertThat(provider.token()).startsWith("token-");
    }

    @Test
    void theSecretIsNotInTheStringForm() {
        assertThat(new ServiceClientProperties(URI.create("http://x/token"), "id", SECRET).toString())
                .doesNotContain(SECRET);
    }

    @Test
    void invalidateMakesTheNextCallFetchANewToken() {
        assertThat(provider.token()).isEqualTo("token-1");
        assertThat(provider.token()).as("cached").isEqualTo("token-1");
        provider.invalidate();
        assertThat(provider.token()).isEqualTo("token-2");
        assertThat(requests.get()).isEqualTo(2);
    }
}
