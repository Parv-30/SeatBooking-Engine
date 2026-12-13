package dev.seatflow.catalog;

import dev.seatflow.catalog.movie.MovieImport;
import dev.seatflow.catalog.show.ShowSeeder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** The one scheduled job: movies first, because shows need them. Runs at startup, then every interval. */
@Component
@ConditionalOnProperty(name = "catalog.tick.enabled", matchIfMissing = true)
public class CatalogTick {

    private static final Logger LOG = LoggerFactory.getLogger(CatalogTick.class);

    private final MovieImport movies;
    private final ShowSeeder shows;
    private boolean republish; // once per start; only the scheduler thread touches it

    public CatalogTick(MovieImport movies, ShowSeeder shows,
            @Value("${CATALOG_SEED_REPUBLISH:false}") boolean republish) {
        this.movies = movies;
        this.shows = shows;
        this.republish = republish;
    }

    @Scheduled(fixedDelayString = "${catalog.tick.interval:1h}")
    public void tick() {
        movies.refreshIfDue();
        int created = shows.seed();
        if (created > 0) {
            LOG.atInfo().addKeyValue("shows", created).log("shows created");
        }
        if (republish) {
            LOG.atInfo().addKeyValue("shows", shows.republish()).log("shows republished");
            republish = false;
        }
    }
}
