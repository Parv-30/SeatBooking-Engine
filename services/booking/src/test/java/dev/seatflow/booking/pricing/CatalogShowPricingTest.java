package dev.seatflow.booking.pricing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.security.ServiceTokenProvider;
import dev.seatflow.platform.web.CorrelationFilter;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** Money: an answer that is not exactly usable is "no price" (503), never a price filled in or converted. */
class CatalogShowPricingTest {

    private static final String GOOD = "{\"showVersion\":1,\"status\":\"ON_SALE\","
            + "\"startsAtUtc\":\"2030-01-01T10:00:00Z\",\"venueTz\":\"Asia/Kolkata\",\"currency\":\"INR\","
            + "\"tiers\":{\"GOLD\":25000},\"seatTiers\":{\"A1\":\"GOLD\"}}";

    private final AtomicInteger tokenCalls = new AtomicInteger();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String body = GOOD;
    private volatile long delayMillis;
    private volatile String correlation;
    private HttpServer server;
    private ServiceTokenProvider tokens;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/token", exchange -> {
            tokenCalls.incrementAndGet();
            reply(exchange, 200, "{\"access_token\":\"t\",\"expires_in\":300}");
        });
        server.createContext("/internal/", exchange -> {
            seen.add(exchange.getRequestURI().getPath() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            correlation = exchange.getRequestHeaders().getFirst(CorrelationFilter.HEADER);
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (status / 100 == 3) {
                exchange.getResponseHeaders().add("Location", "/internal/elsewhere");
            }
            reply(exchange, status, body);
        });
        server.start();
        tokens = new ServiceTokenProvider(URI.create(url() + "/token"), "seatflow-booking", "secret",
                Duration.ofSeconds(1), Duration.ofSeconds(2), Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        tokens.close();
        server.stop(0);
        MDC.clear();
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private CatalogShowPricing client(String baseUrl, CircuitBreaker breaker, boolean withTokens) {
        var beans = new DefaultListableBeanFactory();
        if (withTokens) {
            beans.registerSingleton("tokens", tokens);
        }
        return new CatalogShowPricing(baseUrl, Duration.ofMillis(500), Duration.ofSeconds(1),
                beans.getBeanProvider(ServiceTokenProvider.class), breaker, Bulkhead.ofDefaults("catalog"));
    }

    private CatalogShowPricing client() {
        return client(url(), CircuitBreaker.ofDefaults("catalog"), true);
    }

    private static void refused(ShowPricingPort port, String showId, int status, String code) {
        assertThatThrownBy(() -> port.get(showId)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(status);
            assertThat(e.code()).isEqualTo(code);
        });
    }

    private static void unavailable(ShowPricingPort port) {
        refused(port, "s1", 503, "PRICING_UNAVAILABLE");
    }

    @Test
    void readsCatalogsAnswerWithTheServiceToken() {
        MDC.put(CorrelationFilter.CORRELATION_ID, "corr-1");
        ShowPricing found = client().get("s1");

        assertThat(found).isEqualTo(new ShowPricing(1, "ON_SALE", Instant.parse("2030-01-01T10:00:00Z"),
                "Asia/Kolkata", "INR", java.util.Map.of("GOLD", 25000L), java.util.Map.of("A1", "GOLD")));
        assertThat(seen).containsExactly("/internal/v1/shows/s1/pricing Bearer t");
        assertThat(correlation).isEqualTo("corr-1");
    }

    @Test
    void theShowsNamesAreReadWhenUsableAndNeverStandInTheWayOfAPrice() {
        CatalogShowPricing client = client();
        assertThat(client.get("s1").movieTitle()).isNull();
        body = GOOD.replace("{\"showVersion\"",
                "{\"movieTitle\":\"M\",\"venueName\":\"V\",\"screenName\":\"S\",\"showVersion\"");
        ShowPricing named = client.get("s1");
        assertThat(java.util.List.of(named.movieTitle(), named.venueName(), named.screenName()))
                .containsExactly("M", "V", "S");
        body = GOOD.replace("{\"showVersion\"", "{\"movieTitle\":7,\"venueName\":\"  \",\"screenName\":\""
                + "x".repeat(201) + "\",\"showVersion\"");
        ShowPricing unusable = client.get("s1");
        assertThat(unusable.movieTitle()).isNull();
        assertThat(unusable.venueName()).isNull();
        assertThat(unusable.screenName()).isNull();
        assertThat(unusable.tiers()).containsEntry("GOLD", 25000L);
    }

    @Test
    void aFieldCatalogAddsLaterIsIgnoredAndNothingIsCached() {
        body = GOOD.replace("{\"showVersion\"", "{\"added\":true,\"showVersion\"");
        CatalogShowPricing client = client();
        assertThat(client.get("s1").tiers()).containsEntry("GOLD", 25000L);

        status = 500; // the last answer is not kept as a fallback price
        unavailable(client);
    }

    @Test
    void anUnknownShowIs404OnlyWhenCatalogSaysSo() {
        status = 404;
        body = "{\"code\":\"SHOW_NOT_FOUND\",\"message\":\"Not Found\"}";
        refused(client(), "s1", 404, "SHOW_NOT_FOUND");
        body = "{}"; // a wrong base URL or a missing route is an outage, not an unknown show
        unavailable(client());
    }

    @Test
    void anyOtherStatusIs503AndARedirectIsNotFollowed() {
        for (int bad : new int[] {204, 302, 400, 403, 429, 500, 503}) {
            status = bad;
            body = bad == 204 ? "" : GOOD;
            seen.clear();
            unavailable(client());
            assertThat(seen).hasSize(1);
        }
    }

    @Test
    void anUnusableBodyIs503NeverAPrice() {
        for (String bad : new String[] {
            "not json", "", "[]", "{\"showVersion\":1}", GOOD + "{}",
            GOOD.replace("25000", "25000.5"), GOOD.replace("25000", "\"25000\""), GOOD.replace("25000", "null"),
            GOOD.replace("25000", "0"), GOOD.replace("25000", "-1"), GOOD.replace("25000", "100000001"),
            GOOD.replace("25000", "99999999999999999999"),
            GOOD.replace("\"GOLD\":25000", "\"GOLD\":1,\"GOLD\":25000"),
            GOOD.replace("{\"GOLD\":25000}", "{}"),
            GOOD.replace("{\"A1\":\"GOLD\"}", "{}"), GOOD.replace("{\"A1\":\"GOLD\"}", "{\"A1\":\"PLATINUM\"}"),
            GOOD.replace("{\"A1\":\"GOLD\"}", "{\"A1\":7}"),
            GOOD.replace("\"showVersion\":1", "\"showVersion\":null"),
            GOOD.replace("\"showVersion\":1", "\"showVersion\":\"1\""),
            GOOD.replace("\"showVersion\":1", "\"showVersion\":-1"),
            GOOD.replace("\"status\":\"ON_SALE\",", ""),
            GOOD.replace("2030-01-01T10:00:00Z", "soon"), GOOD.replace("Asia/Kolkata", "Mars/Olympus"),
            GOOD.replace("\"INR\"", "\"USD\""),
            GOOD.replace("\"A1\"", "\"A1" + "x".repeat(1024 * 1024) + "\"")}) {
            body = bad;
            unavailable(client());
        }
    }

    @Test
    void noAnswerInTimeNoConnectionAndNoTokenAre503() {
        delayMillis = 3000;
        unavailable(client());
        delayMillis = 0;
        unavailable(client("http://127.0.0.1:1", CircuitBreaker.ofDefaults("catalog"), true));
        unavailable(client(url(), CircuitBreaker.ofDefaults("catalog"), false));
    }

    @Test
    void anOpenBreakerIs503WithoutACall() {
        CircuitBreaker breaker = CircuitBreaker.of("catalog", CircuitBreakerConfig.custom()
                .slidingWindowSize(2).minimumNumberOfCalls(2).build());
        CatalogShowPricing client = client(url(), breaker, true);
        status = 500;
        unavailable(client);
        unavailable(client);
        status = 200;
        seen.clear();

        unavailable(client);
        assertThat(seen).isEmpty();
    }

    @Test
    void a401ThrowsTheCachedTokenAway() {
        CatalogShowPricing client = client();
        status = 401;
        unavailable(client);
        status = 200;
        client.get("s1");
        assertThat(tokenCalls).hasValue(2);
    }

    @Test
    void anIdThatWouldChangeThePathNeverLeavesBooking() {
        for (String id : new String[] {"..", ".", "a/b", "a?b", "a#b", "%2e%2e", "", "x".repeat(65), null}) {
            refused(client(), id, 404, "SHOW_NOT_FOUND");
        }
        assertThat(seen).isEmpty();
        assertThat(tokenCalls).hasValue(0);
    }
}
