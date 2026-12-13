package dev.seatflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.seatflow.catalog.movie.MovieImport;
import dev.seatflow.catalog.movie.MovieStore;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(OutputCaptureExtension.class)
class MovieImportIT {

    @Test
    void withoutAKeyTheSampleMoviesAreImportedOnce() {
        try (var app = CatalogStack.start("--TMDB_API_KEY=")) {
            var imports = app.getBean(MovieImport.class);
            imports.refreshIfDue();
            imports.refreshIfDue();
            var jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM movie WHERE source = 'SAMPLE'", Integer.class))
                    .isEqualTo(8);
            assertThat(app.getBean(MovieStore.class).seedableIds()).hasSize(8);
        }
    }

    @Test
    void tmdbMoviesReplaceTheSamplesAndTheTokenTravelsOnlyInTheHeader() throws IOException {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer tmdb = stub(seen, 200);
        try (var app = CatalogStack.start("--TMDB_API_KEY=it.read.token",
                "--catalog.tmdb.base-url=http://127.0.0.1:" + tmdb.getAddress().getPort())) {
            var jdbc = app.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO movie (movie_id, source, source_id, title, language) "
                    + "VALUES (gen_random_uuid(), 'SAMPLE', 'old', 'Old', 'en')");
            app.getBean(MovieImport.class).refreshIfDue();
            assertThat(jdbc.queryForMap("SELECT title, language, runtime_minutes, genres::text AS genres, "
                    + "release_date::text AS released, poster_path FROM movie WHERE source = 'TMDB'"))
                    .containsEntry("title", "Stub Film").containsEntry("language", "hi")
                    .containsEntry("runtime_minutes", 121).containsEntry("genres", "{Drama}")
                    .containsEntry("released", "2026-11-01").containsEntry("poster_path", "/p.jpg");
            assertThat(jdbc.queryForObject("SELECT active FROM movie WHERE source_id = 'old'", Boolean.class))
                    .isFalse();
            assertThat(app.getBean(MovieStore.class).lastSuccess("TMDB")).isPresent();
            int calls = seen.size();
            app.getBean(MovieImport.class).refreshIfDue(); // fresh for 24 h: no call
            assertThat(seen).hasSize(calls);
            assertThat(seen).allSatisfy(line -> assertThat(line).startsWith("Bearer it.read.token ")
                    .doesNotContain("api_key"));
        } finally {
            tmdb.stop(0);
        }
    }

    @Test
    void aFailingTmdbFallsBackToSamplesAndNeverLogsTheToken(CapturedOutput output) throws IOException {
        HttpServer tmdb = stub(new CopyOnWriteArrayList<>(), 500);
        try (var app = CatalogStack.start("--TMDB_API_KEY=it.read.token",
                "--catalog.tmdb.base-url=http://127.0.0.1:" + tmdb.getAddress().getPort())) {
            app.getBean(MovieImport.class).refreshIfDue();
            assertThat(app.getBean(MovieStore.class).seedableIds()).hasSize(8);
            assertThat(output.getAll()).doesNotContain("it.read.token");
        } finally {
            tmdb.stop(0);
        }
    }

    private static HttpServer stub(List<String> seen, int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/3/", exchange -> {
            seen.add(exchange.getRequestHeaders().getFirst("Authorization") + " " + exchange.getRequestURI());
            String body = exchange.getRequestURI().getPath().endsWith("now_playing")
                    ? "{\"results\":[{\"id\":7,\"title\":\"Stub Film\",\"overview\":\"o\",\"original_language\":\"hi\","
                            + "\"poster_path\":\"/p.jpg\",\"release_date\":\"2026-11-01\",\"adult\":false}]}"
                    : "{\"runtime\":121,\"genres\":[{\"id\":18,\"name\":\"Drama\"}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }
}
