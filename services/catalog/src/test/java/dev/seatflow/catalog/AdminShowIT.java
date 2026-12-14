package dev.seatflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.catalog.show.AdminShows;
import dev.seatflow.catalog.show.SeedPlan;
import dev.seatflow.catalog.show.ShowSeeder;
import dev.seatflow.catalog.show.VenueStore;
import dev.seatflow.events.Actor;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A show added by hand: once, on a free screen, by an admin who signed in just now. */
class AdminShowIT {

    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private static final String PRICES = "{\"PREMIUM\":35000,\"GOLD\":25000,\"SILVER\":15000}";
    private static final UUID MOVIE = UUID.randomUUID();
    private static TestIssuer issuer;
    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void start() throws Exception {
        issuer = new TestIssuer();
        app = CatalogStack.startTrusting(issuer.arguments());
        jdbc = app.getBean(JdbcTemplate.class);
        app.getBean(VenueStore.class).ensure(SeedPlan.load());
        jdbc.update("INSERT INTO movie (movie_id, source, source_id, title, language) "
                + "VALUES (?, 'SAMPLE', 'admin-it', 'Admin IT', 'en')", MOVIE);
    }

    @AfterAll
    static void stop() {
        app.close();
        issuer.close();
    }

    /** An hour after a seeded slot of the plan, so the seeder would overlap it. */
    private static Instant at(int daysAhead) {
        return LocalDate.now(ZONE).plusDays(daysAhead).atTime(LocalTime.of(15, 0)).atZone(ZONE).toInstant();
    }

    private static String show(String screen, Instant startsAt, String prices) {
        return "{\"movieId\":\"" + MOVIE + "\",\"screenId\":\"" + screen + "\",\"startsAt\":\"" + startsAt
                + "\",\"hot\":false,\"prices\":" + prices + "}";
    }

    private static HttpResponse<String> send(String method, String path, String token, String key, String body)
            throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static HttpResponse<String> post(String key, String body) throws Exception {
        return send("POST", "/admin/v1/catalog/shows", issuer.token("admin", "seatflow-admin"), key, body);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    @Test
    void anAdminAddsOneShowOnceAndSeatIsTold() throws Exception {
        String key = key();
        String body = show("mum-lumen-1", at(3), PRICES);
        assertThat(post(key, body).statusCode()).isEqualTo(201);
        var repeat = post(key, body);
        assertThat(repeat.statusCode()).isEqualTo(201);
        assertThat(repeat.body()).contains(key);
        assertThat(count("SELECT count(*) FROM show WHERE show_id = ?::uuid", key)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM show_price WHERE show_id = ?::uuid", key)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM outbox WHERE body->>'type' = 'ShowUpserted' "
                + "AND body->'actor'->>'role' = 'admin' AND body->>'aggregateId' = ?", key)).isEqualTo(1);
        assertThat(post(key, show("mum-lumen-1", at(4), PRICES)).body()).contains("IDEMPOTENCY_KEY_REUSED");
        assertThat(post(key(), show("mum-lumen-1", at(3).plus(1, ChronoUnit.HOURS), PRICES)).body())
                .contains("SCREEN_BUSY");

        // the hourly seeder fills the other slots but puts none within three hours of the hand-made show
        app.getBean(ShowSeeder.class).seed();
        assertThat(count("SELECT count(*) FROM show WHERE screen_id = 'mum-lumen-1' "
                + "AND starts_at > ?::timestamptz - interval '3 hours' "
                + "AND starts_at < ?::timestamptz + interval '3 hours'", at(3).toString(), at(3).toString()))
                .isEqualTo(1);
    }

    /** The seeder must not look for an overlap while a hand-made show is still uncommitted. */
    @Test
    void theSeederWaitsForAShowBeingAdded() throws Exception {
        jdbc.update("DELETE FROM show_price WHERE show_id IN (SELECT show_id FROM show WHERE screen_id = 'del-marigold-1')");
        jdbc.update("DELETE FROM show WHERE screen_id = 'del-marigold-1'");
        var seeding = new FutureTask<>(() -> app.getBean(ShowSeeder.class).seed());
        new TransactionTemplate(app.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
            app.getBean(AdminShows.class).create(new AdminShows.NewShow(UUID.randomUUID(), MOVIE, "del-marigold-1",
                    at(2), false, Map.of("PREMIUM", 35000L, "GOLD", 25000L, "SILVER", 15000L)),
                    new Actor("user-1", "admin"));
            new Thread(seeding).start();
            assertThatThrownBy(() -> seeding.get(3, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
        });
        seeding.get(30, TimeUnit.SECONDS);
        assertThat(count("SELECT count(*) FROM show WHERE screen_id = 'del-marigold-1' "
                + "AND starts_at > ?::timestamptz - interval '3 hours' "
                + "AND starts_at < ?::timestamptz + interval '3 hours'", at(2).toString(), at(2).toString()))
                .isEqualTo(1);
    }

    @Test
    void whatCannotBeSoldIsRefused() throws Exception {
        assertThat(post(key(), show("mum-lumen-2", Instant.now().minusSeconds(60), PRICES)).body())
                .contains("START_OUT_OF_RANGE");
        assertThat(post(key(), show("mum-lumen-2", at(61), PRICES)).body()).contains("START_OUT_OF_RANGE");
        assertThat(post(key(), show("nowhere-9", at(5), PRICES)).body()).contains("SCREEN_NOT_FOUND");
        assertThat(post(key(), show("mum-lumen-2", at(5), PRICES).replace(MOVIE.toString(), key())).body())
                .contains("MOVIE_NOT_FOUND");
        for (String prices : new String[] {"{\"GOLD\":25000}", "{\"PREMIUM\":35000,\"GOLD\":25000,\"SILVER\":99}",
                "{\"PREMIUM\":35000,\"GOLD\":25000.5,\"SILVER\":15000}",
                "{\"PREMIUM\":35000,\"GOLD\":25000,\"SILVER\":18446744073709566616}"}) {
            assertThat(post(key(), show("mum-lumen-2", at(5), prices)).body()).as(prices).contains("INVALID_PRICES");
        }
        assertThat(post(null, show("mum-lumen-2", at(5), PRICES)).body()).contains("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(post("abc", show("mum-lumen-2", at(5), PRICES)).body()).contains("INVALID_IDEMPOTENCY_KEY");
        assertThat(post(key(), "{\"movieId\":").body()).contains("INVALID_REQUEST");
        assertThat(count("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminActionFailed'")).isPositive();
    }

    @Test
    void anOldSignInAddsNothing() throws Exception {
        String key = key();
        var reply = send("POST", "/admin/v1/catalog/shows",
                issuer.token("admin", "seatflow-admin", Instant.now().minusSeconds(600)), key,
                show("blr-orbit-1", at(5), PRICES));
        assertThat(reply.statusCode()).isEqualTo(403);
        assertThat(reply.body()).contains("REAUTH_REQUIRED");
        assertThat(count("SELECT count(*) FROM show WHERE show_id = ?::uuid", key)).isZero();
    }

    @Test
    void anAdminPicksFromTheScreensAndTheReadIsRecorded() throws Exception {
        var reply = send("GET", "/admin/v1/catalog/screens", issuer.token("admin", "seatflow-admin"), null, null);
        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.body()).contains("\"screenId\":\"mum-lumen-1\"", "\"venueName\":\"Lumen Cineplex\"",
                "\"timezone\":\"Asia/Kolkata\"", "SILVER");
        assertThat(count("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminViewed'")).isPositive();
    }

    @Test
    void anyoneElseIsRefusedAndAudited() throws Exception {
        String key = key();
        assertThat(send("POST", "/admin/v1/catalog/shows", issuer.token("customer", "seatflow-web"), key,
                show("blr-orbit-2", at(9), PRICES)).statusCode()).isEqualTo(403);
        assertThat(count("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminActionDenied'")).isPositive();
        assertThat(count("SELECT count(*) FROM show WHERE show_id = ?::uuid", key)).isZero();
    }
}
