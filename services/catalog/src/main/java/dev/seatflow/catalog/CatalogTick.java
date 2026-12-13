package dev.seatflow.catalog;

import dev.seatflow.catalog.movie.MovieImport;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** The one scheduled job: movies first, because shows need them. Runs at startup, then every interval. */
@Component
@ConditionalOnProperty(name = "catalog.tick.enabled", matchIfMissing = true)
public class CatalogTick {

    private final MovieImport movies;

    public CatalogTick(MovieImport movies) {
        this.movies = movies;
    }

    @Scheduled(fixedDelayString = "${catalog.tick.interval:1h}")
    public void tick() {
        movies.refreshIfDue();
    }
}
