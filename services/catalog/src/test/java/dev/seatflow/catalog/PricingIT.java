package dev.seatflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.catalog.movie.MovieImport;
import dev.seatflow.catalog.show.ShowSeeder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

class PricingIT {

    @Test
    void onlyBookingReadsThePricingOfASeededShow() throws Exception {
        try (var issuer = new TestIssuer()) {
            List<String> args = new ArrayList<>(List.of(issuer.arguments()));
            args.add("--TMDB_API_KEY=");
            try (var app = CatalogStack.startTrusting(args.toArray(String[]::new))) {
                app.getBean(MovieImport.class).refreshIfDue();
                app.getBean(ShowSeeder.class).seed();
                var jdbc = app.getBean(JdbcTemplate.class);
                UUID show = jdbc.queryForObject(
                        "SELECT show_id FROM show WHERE screen_id = 'mum-lumen-1' ORDER BY starts_at DESC LIMIT 1",
                        UUID.class);
                String path = "/internal/v1/shows/" + show + "/pricing";
                String booking = issuer.token("service", "seatflow-booking");

                assertThat(get(app, path, null).statusCode()).isEqualTo(401);
                assertThat(get(app, path, issuer.token("customer", "seatflow-booking")).statusCode()).isEqualTo(403);
                assertThat(get(app, path, issuer.token("service", "seatflow-notification")).statusCode())
                        .isEqualTo(403);

                HttpResponse<String> answer = get(app, path, booking);
                assertThat(answer.statusCode()).isEqualTo(200);
                JsonNode pricing = new ObjectMapper().readTree(answer.body());
                assertThat(pricing.path("status").asText()).isEqualTo("ON_SALE");
                assertThat(pricing.path("currency").asText()).isEqualTo("INR");
                assertThat(pricing.path("showVersion").asLong()).isEqualTo(1);
                assertThat(pricing.path("venueTz").asText()).isEqualTo("Asia/Kolkata");
                Map<String, Object> names = jdbc.queryForMap("SELECT m.title, v.name AS venue, sc.name AS screen "
                        + "FROM show s JOIN movie m USING (movie_id) JOIN screen sc USING (screen_id) "
                        + "JOIN venue v USING (venue_id) WHERE s.show_id = ?", show);
                assertThat(pricing.path("movieTitle").asText()).isEqualTo(names.get("title"));
                assertThat(pricing.path("venueName").asText()).isEqualTo(names.get("venue"));
                assertThat(pricing.path("screenName").asText()).isEqualTo(names.get("screen"));
                assertThat(pricing.path("startsAtUtc").asText()).endsWith("Z");
                assertThat(pricing.path("seatTiers")).hasSize(120)
                        .allSatisfy(tier -> assertThat(pricing.path("tiers").has(tier.asText())).isTrue());

                jdbc.update("UPDATE show SET booking_cutoff = now() - interval '1 second' WHERE show_id = ?", show);
                assertThat(new ObjectMapper().readTree(get(app, path, booking).body()).path("status").asText())
                        .isEqualTo("CLOSED");

                for (String unknown : List.of(UUID.randomUUID().toString(), "nope")) {
                    HttpResponse<String> missing = get(app, "/internal/v1/shows/" + unknown + "/pricing", booking);
                    assertThat(missing.statusCode()).isEqualTo(404);
                    assertThat(missing.body()).contains("SHOW_NOT_FOUND");
                }
            }
        }
    }

    private static HttpResponse<String> get(ConfigurableApplicationContext app, String path, String token)
            throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
