package dev.seatflow.catalog.movie;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The two TMDB calls Catalog needs. The token travels only in the Authorization header: a URL would reach
 * logs and traces. Redirects are not followed (the JDK default), so it never reaches another host.
 */
@Component
public class TmdbClient {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY = 1024 * 1024;
    private static final int MAX_MOVIES = 20;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String baseUrl;
    private final String token;

    public TmdbClient(@Value("${catalog.tmdb.base-url}") String baseUrl, @Value("${catalog.tmdb.token:}") String token) {
        this.baseUrl = baseUrl;
        this.token = token.strip();
    }

    public boolean configured() {
        return !token.isEmpty();
    }

    /** Now playing in India, with runtime and genres. Failures carry a status or a class name, never the request. */
    public List<NewMovie> nowPlaying() throws IOException, InterruptedException {
        List<NewMovie> out = new ArrayList<>();
        for (JsonNode item : get("/3/movie/now_playing?language=en-US&region=IN&page=1").path("results")) {
            if (out.size() == MAX_MOVIES) {
                break;
            }
            if (item.path("adult").asBoolean() || !item.path("id").canConvertToLong()
                    || item.path("title").asText("").isBlank()) {
                continue;
            }
            String id = Long.toString(item.path("id").asLong());
            JsonNode detail = get("/3/movie/" + id + "?language=en-US");
            List<String> genres = new ArrayList<>();
            detail.path("genres").forEach(g -> genres.add(g.path("name").asText("")));
            String poster = item.path("poster_path").asText("");
            int runtime = detail.path("runtime").asInt(0);
            out.add(new NewMovie(id, item.path("title").asText(), item.path("overview").asText(""),
                    item.path("original_language").asText("en"), genres,
                    runtime > 0 ? runtime : null,
                    date(item.path("release_date").asText("")),
                    poster.matches("/[A-Za-z0-9._-]{1,100}") ? poster : null));
        }
        return out;
    }

    private static LocalDate date(String text) {
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            return null; // TMDB sends "" for an unknown date
        }
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token).header("Accept", "application/json").build();
        // HttpRequest.timeout ends at the headers; get(...) bounds the body too, so a stall cannot hold the tick
        var exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            HttpResponse<byte[]> response = exchange.get(10, TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                throw new IOException("TMDB answered " + response.statusCode());
            }
            if (response.body().length > MAX_BODY) {
                throw new IOException("TMDB answer too large");
            }
            return JSON.readTree(response.body());
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("TMDB request failed");
        } finally {
            exchange.cancel(true);
        }
    }
}
