package dev.seatflow.catalog.show;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.catalog.movie.MovieStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Creates the rolling week of shows and tells Seat about each one through the outbox. */
@Component
public class ShowSeeder {

    static final String TOPIC = "catalog.events";
    private static final Actor SYSTEM = new Actor("catalog", "system");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final VenueStore venues;
    private final MovieStore movies;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SeedPlan plan = SeedPlan.load();

    public ShowSeeder(JdbcTemplate jdbc, VenueStore venues, MovieStore movies, OutboxWriter outbox,
            PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.venues = venues;
        this.movies = movies;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /** Creates the missing shows of the coming days. One transaction per show: row, prices and event together. */
    public int seed() {
        venues.ensure(plan);
        List<UUID> films = movies.seedableIds();
        if (films.isEmpty()) {
            return 0;
        }
        int created = 0;
        for (SeedPlan.Planned show : plan.upcoming(clock.instant())) {
            if (create(show, films.get((int) Math.floorMod(show.turn(), (long) films.size())))) {
                created++;
            }
        }
        return created;
    }

    private boolean create(SeedPlan.Planned show, UUID film) {
        SeedPlan.Screen screen = show.screen();
        UUID showId = UUID.nameUUIDFromBytes((screen.id() + "|" + show.startsAt()).getBytes(StandardCharsets.UTF_8));
        return Boolean.TRUE.equals(tx.execute(status -> {
            AdminShows.lockScreen(jdbc, screen.id());
            // not on top of a show an admin added by hand; seeded slots are at least this far apart
            int inserted = jdbc.update("INSERT INTO show (show_id, movie_id, screen_id, starts_at, booking_cutoff, hot) "
                    + "SELECT ?, ?, ?, ?::timestamptz, ?::timestamptz, ? WHERE NOT EXISTS (SELECT 1 FROM show "
                    + "WHERE screen_id = ? AND starts_at > ? AND starts_at < ?) ON CONFLICT DO NOTHING",
                    showId, film, screen.id(), Timestamp.from(show.startsAt()), Timestamp.from(show.cutoff()),
                    show.hot(), screen.id(), Timestamp.from(show.startsAt().minus(AdminShows.GAP)),
                    Timestamp.from(show.startsAt().plus(AdminShows.GAP)));
            if (inserted == 0) {
                return false;
            }
            plan.layouts().get(screen.layout()).forEach(block -> jdbc.update(
                    "INSERT INTO show_price (show_id, tier, price_paise) VALUES (?, ?, ?)",
                    showId, block.tier(), plan.prices().get(block.tier())));
            publish(showId, screen.id(), show.hot());
            return true;
        }));
    }

    /** Sends every upcoming show again, same version: repairs a Seat that lost its rows. Seat ignores the rest. */
    public int republish() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT show_id, screen_id, hot FROM show WHERE booking_cutoff > ? ORDER BY starts_at, show_id",
                Timestamp.from(clock.instant()));
        rows.forEach(row -> tx.executeWithoutResult(status -> publish((UUID) row.get("show_id"),
                (String) row.get("screen_id"), (Boolean) row.get("hot"))));
        return rows.size();
    }

    /** Inside the caller's transaction. */
    private void publish(UUID showId, String screenId, boolean hot) {
        List<String> seats = jdbc.queryForList("SELECT seat_id FROM seat_template WHERE screen_id = ? "
                + "ORDER BY row_label, seat_number", String.class, screenId);
        outbox.add(new EventDraft("ShowUpserted", showId.toString(), SYSTEM, null, payload(showId, hot, seats)),
                TOPIC, showId.toString());
    }

    static String payload(UUID showId, boolean hot, List<String> seatIds) {
        ObjectNode payload = JSON.createObjectNode().put("showId", showId.toString()).put("showVersion", 1)
                .put("status", "OPEN").put("hot", hot).put("layoutVersion", 1);
        ArrayNode seats = payload.putArray("seatIds");
        seatIds.forEach(seats::add);
        return payload.toString();
    }
}
