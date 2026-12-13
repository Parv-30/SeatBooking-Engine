package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.BookingStack.Reply;
import dev.seatflow.booking.testsupport.StubPayment;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** CreateBooking priced by Catalog: the price is Catalog's, and without it nothing is written. */
@Testcontainers
class CatalogPricingIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static final AtomicInteger STATUS = new AtomicInteger(200);
    private static StubPayment payment;
    private static HttpServer catalog;
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() throws IOException {
        payment = StubPayment.start();
        catalog = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        catalog.createContext("/internal/v1/shows/", exchange -> {
            byte[] body = ("{\"showVersion\":1,\"status\":\"ON_SALE\",\"startsAtUtc\":\""
                    + Instant.now().plus(3, ChronoUnit.DAYS) + "\",\"venueTz\":\"Asia/Kolkata\",\"currency\":\"INR\","
                    + "\"tiers\":{\"GOLD\":25000},\"seatTiers\":{\"A1\":\"GOLD\",\"A2\":\"GOLD\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(STATUS.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        catalog.start();
        app = BookingStack.start(POSTGRES,
                "--catalog.base-url=http://127.0.0.1:" + catalog.getAddress().getPort(),
                "--payment.base-url=" + payment.url(),
                "--seatflow.security.client.token-url=" + payment.tokenUrl(),
                "--seatflow.security.client.client-id=seatflow-booking",
                "--seatflow.security.client.client-secret=it-only-secret");
    }

    @AfterAll
    static void stop() throws Exception {
        app.close();
        payment.close();
        catalog.stop(0);
    }

    @Test
    void theAmountIsCatalogsAndAnOutageRefusesWithoutWritingButReplaysStillAnswer() throws Exception {
        var jdbc = app.getBean(JdbcTemplate.class);
        STATUS.set(200);
        String key = UUID.randomUUID().toString();
        Reply created = post(key, "h1");
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT amount_paise FROM booking", Long.class)).isEqualTo(50000L);
        long outbox = jdbc.queryForObject("SELECT count(*) FROM outbox", Long.class);

        STATUS.set(500);
        Reply refused = post(UUID.randomUUID().toString(), "h2");
        assertThat(refused.status()).isEqualTo(503);
        assertThat(refused.body()).contains("PRICING_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox", Long.class)).isEqualTo(outbox);
        assertThat(post(key, "h1").status()).isEqualTo(200);
    }

    private static Reply post(String key, String hold) throws Exception {
        String token = BookingStack.token("user-alice",
                Map.of("name", "Alice Example", "email", "alice@example.test"), "customer");
        return BookingStack.call(app, "POST", "/v1/bookings", token, key, "{\"showId\":\"show-1\",\"showVersion\":1,"
                + "\"holdId\":\"" + hold + "\",\"fencing\":{\"generation\":1,\"counter\":5},"
                + "\"seatIds\":[\"A1\",\"A2\"]}");
    }
}
