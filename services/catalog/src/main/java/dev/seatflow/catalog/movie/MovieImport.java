package dev.seatflow.catalog.movie;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** Fills the movie cache from TMDB, or with the bundled made-up movies when TMDB cannot be used. */
@Component
public class MovieImport {

    private static final Duration FRESH = Duration.ofHours(24);
    private static final Logger LOG = LoggerFactory.getLogger(MovieImport.class);

    private final TmdbClient tmdb;
    private final MovieStore movies;
    private final Clock clock;
    private final List<NewMovie> samples;

    public MovieImport(TmdbClient tmdb, MovieStore movies, Clock clock) throws IOException {
        this.tmdb = tmdb;
        this.movies = movies;
        this.clock = clock;
        try (InputStream in = new ClassPathResource("sample-movies.json").getInputStream()) {
            // the record has a LocalDate component, which plain Jackson refuses to map
            this.samples = List.of(
                    new ObjectMapper().registerModule(new JavaTimeModule()).readValue(in, NewMovie[].class));
        }
    }

    /** At most one TMDB import a day; a failure keeps the cached rows and is tried again at the next tick. */
    public void refreshIfDue() {
        if (!tmdb.configured()) {
            importSamples();
            return;
        }
        if (movies.lastSuccess("TMDB").filter(at -> at.plus(FRESH).isAfter(clock.instant())).isPresent()) {
            return;
        }
        try {
            List<NewMovie> found = tmdb.nowPlaying();
            if (found.isEmpty()) {
                throw new IOException("TMDB answered with no movies");
            }
            found.forEach(m -> movies.upsert("TMDB", m));
            movies.retireAllBut(found.stream().map(NewMovie::sourceId).toList());
            movies.succeeded("TMDB", clock.instant());
            LOG.atInfo().addKeyValue("movies", found.size()).log("imported movies from TMDB");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            // the class name only: an exception message can quote the request header, token included
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getName()).log("TMDB import failed");
            if (movies.isEmpty()) {
                importSamples();
            }
        }
    }

    private void importSamples() {
        samples.forEach(m -> movies.upsert("SAMPLE", m));
    }
}
