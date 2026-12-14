package dev.seatflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/** Browse and search over its own rows, without a token. */
class BrowseIT {

    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private static final LocalDate DAY = LocalDate.now(ZONE).plusDays(2);
    private static final UUID MONSOON = UUID.randomUUID();
    private static final UUID SALT = UUID.randomUUID();
    private static final UUID SHOW = UUID.randomUUID();

    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        app = CatalogStack.start("--TMDB_API_KEY=");
        var jdbc = app.getBean(JdbcTemplate.class);
        movie(jdbc, MONSOON, "Monsoon Tickets", "hi", "Comedy");
        movie(jdbc, SALT, "Salt and Orbit", "en", "Science Fiction");
        jdbc.update("INSERT INTO venue VALUES ('m', 'M', 'Mumbai', 'Asia/Kolkata'), "
                + "('d', 'D', 'Delhi', 'Asia/Kolkata')");
        jdbc.update("INSERT INTO screen VALUES ('m1', 'm', 'One', 1), ('d1', 'd', 'One', 1)");
        jdbc.update("INSERT INTO seat_template VALUES ('m1', 'A1', 'A', 1, 'GOLD'), ('m1', 'A2', 'A', 2, 'GOLD')");
        Instant at = DAY.atTime(12, 0).atZone(ZONE).toInstant();
        show(jdbc, SHOW, MONSOON, "m1", at, 25000);
        show(jdbc, UUID.randomUUID(), SALT, "d1", at, 15000);
        show(jdbc, UUID.randomUUID(), SALT, "m1", at.plus(1, ChronoUnit.HOURS), 35000);
        show(jdbc, UUID.randomUUID(), MONSOON, "d1", Instant.now().minus(1, ChronoUnit.DAYS), 25000);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "''                                  | 3",
        "city=mumbai                         | 2",
        "q=mons                              | 1",
        "q=salt+orb                          | 2",
        "genre=comedy                        | 1",
        "language=en                         | 2",
        "minPricePaise=20000                 | 2",
        "maxPricePaise=20000                 | 1",
        "city=Delhi&q=monsoon                | 0",
        "q=%27%29%3B--                       | 0"
    })
    void filtersShows(String query, int expected) throws Exception {
        assertThat(json("/v1/shows?" + query).path("items")).hasSize(expected);
    }

    @Test
    void filtersByTheVenuesLocalDateAndByMovie() throws Exception {
        assertThat(json("/v1/shows?date=" + DAY).path("items")).hasSize(3);
        assertThat(json("/v1/shows?date=" + DAY.plusDays(1)).path("items")).isEmpty();
        assertThat(json("/v1/shows?movieId=" + SALT).path("items")).hasSize(2);
        JsonNode movies = json("/v1/movies?city=Delhi").path("items");
        assertThat(movies).hasSize(1);
        assertThat(movies.get(0).path("title").asText()).isEqualTo("Salt and Orbit");
        assertThat(json("/v1/movies/" + SALT).path("movie").path("language").asText()).isEqualTo("en");
        assertThat(json("/v1/cities")).extracting(JsonNode::asText).containsExactly("Delhi", "Mumbai");
    }

    @Test
    void aShowCarriesItsPricesAndSeats() throws Exception {
        JsonNode detail = json("/v1/shows/" + SHOW);
        assertThat(detail.path("show").path("movieTitle").asText()).isEqualTo("Monsoon Tickets");
        assertThat(detail.path("prices").path("GOLD").asLong()).isEqualTo(25000);
        assertThat(detail.path("seats")).hasSize(2);
        assertThat(detail.path("seats").get(0).path("seatId").asText()).isEqualTo("A1");
        assertThat(detail.path("seats").get(0).path("row").asText()).isEqualTo("A");
        assertThat(detail.path("seats").get(0).path("number").asInt()).isEqualTo(1);
        assertThat(detail.path("seats").get(0).path("tier").asText()).isEqualTo("GOLD");
    }

    @Test
    void aShowCarriesItsPoster() throws Exception {
        var jdbc = app.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE movie SET poster_path = '/p.jpg' WHERE movie_id = ?", MONSOON);
        try {
            assertThat(json("/v1/shows/" + SHOW).path("show").path("posterUrl").asText())
                    .isEqualTo("https://image.tmdb.org/t/p/w500/p.jpg");
            JsonNode listed = json("/v1/shows?movieId=" + MONSOON).path("items").get(0);
            assertThat(listed.path("posterUrl").asText()).isEqualTo("https://image.tmdb.org/t/p/w500/p.jpg");
            assertThat(json("/v1/shows?movieId=" + SALT).path("items").get(0).path("posterUrl").isNull()).isTrue();
        } finally {
            jdbc.update("UPDATE movie SET poster_path = NULL WHERE movie_id = ?", MONSOON);
        }
    }

    @Test
    void errorsAndAttribution() throws Exception {
        assertThat(get("/v1/shows/" + UUID.randomUUID()).statusCode()).isEqualTo(404);
        assertThat(get("/v1/shows/abc").body()).contains("SHOW_NOT_FOUND");
        assertThat(get("/v1/shows?size=51").statusCode()).isEqualTo(400);
        assertThat(get("/v1/shows?minPricePaise=2&maxPricePaise=1").statusCode()).isEqualTo(400);
        assertThat(json("/v1/movies").path("attribution").isNull()).isTrue();

        var jdbc = app.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE movie SET source = 'TMDB' WHERE movie_id = ?", SALT);
        try {
            assertThat(json("/v1/movies").path("attribution").asText()).contains("TMDB API");
        } finally {
            jdbc.update("UPDATE movie SET source = 'SAMPLE' WHERE movie_id = ?", SALT);
        }
    }

    private static void movie(JdbcTemplate jdbc, UUID id, String title, String language, String genre) {
        jdbc.update("INSERT INTO movie (movie_id, source, source_id, title, language, genres) "
                + "VALUES (?, 'SAMPLE', ?, ?, ?, ARRAY[?])", id, id.toString(), title, language, genre);
    }

    private static void show(JdbcTemplate jdbc, UUID id, UUID movie, String screen, Instant startsAt, long price) {
        jdbc.update("INSERT INTO show (show_id, movie_id, screen_id, starts_at, booking_cutoff, hot) "
                + "VALUES (?, ?, ?, ?, ?, false)", id, movie, screen, java.sql.Timestamp.from(startsAt),
                java.sql.Timestamp.from(startsAt.minus(15, ChronoUnit.MINUTES)));
        jdbc.update("INSERT INTO show_price (show_id, tier, price_paise) VALUES (?, 'GOLD', ?)", id, price);
    }

    private static HttpResponse<String> get(String path) throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static JsonNode json(String path) throws Exception {
        HttpResponse<String> response = get(path);
        assertThat(response.statusCode()).isEqualTo(200);
        return new ObjectMapper().readTree(response.body());
    }
}
