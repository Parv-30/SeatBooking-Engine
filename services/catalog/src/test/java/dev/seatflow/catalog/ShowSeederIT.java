package dev.seatflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.catalog.movie.MovieImport;
import dev.seatflow.catalog.show.ShowSeeder;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class ShowSeederIT {

    @Test
    void seedsAWeekOfShowsOnceEachWithItsEvent() throws Exception {
        try (var app = CatalogStack.start("--TMDB_API_KEY=")) {
            app.getBean(MovieImport.class).refreshIfDue();
            var seeder = app.getBean(ShowSeeder.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            int created = seeder.seed();
            assertThat(created).isBetween(6 * 4 * 6, 6 * 4 * 7); // today's past slots are skipped
            assertThat(seeder.seed()).isZero();
            assertThat(count(jdbc, "show")).isEqualTo(created);
            assertThat(count(jdbc, "outbox")).isEqualTo(created);
            assertThat(count(jdbc, "show_price")).isEqualTo(created * 3);

            String body = jdbc.queryForObject("SELECT o.body::text FROM outbox o JOIN show s "
                    + "ON o.key = s.show_id::text WHERE s.hot LIMIT 1", String.class);
            JsonNode event = new ObjectMapper().readTree(body);
            assertThat(event.path("type").asText()).isEqualTo("ShowUpserted");
            assertThat(event.path("producer").asText()).isEqualTo("catalog");
            assertThat(event.path("aggregateSeq").asInt()).isEqualTo(1);
            assertThat(event.path("payload").path("status").asText()).isEqualTo("OPEN");
            assertThat(event.path("payload").path("showVersion").asInt()).isEqualTo(1);
            assertThat(event.path("payload").path("seatIds")).hasSize(500);
            assertThat(event.path("payload").path("seatIds").get(0).asText()).isEqualTo("A1");
        }
    }

    @Test
    void republishRepeatsUpcomingShowsUnderNewEventIds() {
        try (var app = CatalogStack.start("--TMDB_API_KEY=")) {
            app.getBean(MovieImport.class).refreshIfDue();
            var seeder = app.getBean(ShowSeeder.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            int created = seeder.seed();
            assertThat(seeder.republish()).isEqualTo(created);
            assertThat(count(jdbc, "outbox")).isEqualTo(created * 2);
            assertThat(jdbc.queryForObject("SELECT count(DISTINCT event_id) FROM outbox", Integer.class))
                    .isEqualTo(created * 2);
        }
    }

    @Test
    void aSeededScreenIsNotChangedByASecondSeed() {
        try (var app = CatalogStack.start("--TMDB_API_KEY=")) {
            app.getBean(MovieImport.class).refreshIfDue();
            var jdbc = app.getBean(JdbcTemplate.class);
            app.getBean(ShowSeeder.class).seed();
            jdbc.update("DELETE FROM seat_template WHERE screen_id = 'mum-lumen-1' AND seat_id = 'A1'");
            app.getBean(ShowSeeder.class).seed();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_template WHERE screen_id = 'mum-lumen-1'",
                    Integer.class)).isEqualTo(119);
        }
    }

    private static int count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
