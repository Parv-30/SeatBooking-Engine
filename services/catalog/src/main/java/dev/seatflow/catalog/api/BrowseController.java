package dev.seatflow.catalog.api;

import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.security.PublicRead;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Public browsing and search: reference data only, readable without a token. */
@RestController
@RequestMapping("/v1")
public class BrowseController {

    private final BrowseQueries queries;

    public BrowseController(BrowseQueries queries) {
        this.queries = queries;
    }

    @Bean
    static PublicRead openMovies() {
        return new PublicRead("/v1/movies/**");
    }

    @Bean
    static PublicRead openShows() {
        return new PublicRead("/v1/shows/**");
    }

    @Bean
    static PublicRead openCities() {
        return new PublicRead("/v1/cities");
    }

    @GetMapping("/movies")
    public BrowseQueries.Page<BrowseQueries.MovieView> movies(
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "city", required = false) String city,
            @RequestParam(name = "date", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(name = "genre", required = false) String genre,
            @RequestParam(name = "language", required = false) String language,
            @RequestParam(name = "minPricePaise", required = false) Long minPricePaise,
            @RequestParam(name = "maxPricePaise", required = false) Long maxPricePaise,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return queries.movies(new SearchFilter(q, city, date, genre, language, minPricePaise, maxPricePaise, null,
                page, size));
    }

    @GetMapping("/movies/{movieId}")
    public BrowseQueries.MovieDetail movie(@PathVariable("movieId") String movieId) {
        return queries.movie(id(movieId, "MOVIE_NOT_FOUND"))
                .orElseThrow(() -> new ApiException(404, "MOVIE_NOT_FOUND"));
    }

    @GetMapping("/shows")
    public BrowseQueries.Page<BrowseQueries.ShowView> shows(
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "city", required = false) String city,
            @RequestParam(name = "date", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(name = "genre", required = false) String genre,
            @RequestParam(name = "language", required = false) String language,
            @RequestParam(name = "minPricePaise", required = false) Long minPricePaise,
            @RequestParam(name = "maxPricePaise", required = false) Long maxPricePaise,
            @RequestParam(name = "movieId", required = false) UUID movieId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return queries.shows(new SearchFilter(q, city, date, genre, language, minPricePaise, maxPricePaise, movieId,
                page, size));
    }

    @GetMapping("/shows/{showId}")
    public BrowseQueries.ShowDetail show(@PathVariable("showId") String showId) {
        return queries.show(id(showId, "SHOW_NOT_FOUND"))
                .orElseThrow(() -> new ApiException(404, "SHOW_NOT_FOUND"));
    }

    @GetMapping("/cities")
    public List<String> cities() {
        return queries.cities();
    }

    private static UUID id(String text, String notFound) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new ApiException(404, notFound);
        }
    }
}
