package dev.seatflow.catalog.show;

import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A show added by hand. Insert-only, like the seeded ones; the request's key is the show id. */
@Component
public class AdminShows {

    public record ScreenOption(String screenId, String screenName, String venueName, String city, String timezone,
            List<String> tiers) {}

    public record NewShow(UUID showId, UUID movieId, String screenId, Instant startsAt, boolean hot,
            Map<String, Long> prices) {}

    /** No two shows of one screen start closer than this. */
    static final Duration GAP = Duration.ofHours(3);
    private static final long MAX_PRICE = 10_000_000;

    private final JdbcTemplate jdbc;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration cutoff = Duration.ofMinutes(SeedPlan.load().cutoffMinutes());

    public AdminShows(JdbcTemplate jdbc, OutboxWriter outbox, PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    public List<ScreenOption> screens() {
        return jdbc.query("SELECT sc.screen_id, sc.name, v.name AS venue, v.city, v.timezone, "
                + "(SELECT array_agg(DISTINCT t.tier) FROM seat_template t WHERE t.screen_id = sc.screen_id) AS tiers "
                + "FROM screen sc JOIN venue v ON v.venue_id = sc.venue_id ORDER BY v.city, v.name, sc.name",
                (rs, n) -> {
                    Array tiers = rs.getArray("tiers");
                    return new ScreenOption(rs.getString("screen_id"), rs.getString("name"), rs.getString("venue"),
                            rs.getString("city"), rs.getString("timezone"),
                            tiers == null ? List.of() : List.of((String[]) tiers.getArray()));
                });
    }

    public void create(NewShow show, Actor admin) {
        tx.executeWithoutResult(status -> {
            lockScreen(jdbc, show.screenId());
            if (count("SELECT count(*) FROM show WHERE show_id = ?", show.showId()) > 0) {
                requireSame(show);
                return;
            }
            List<String> tiers = jdbc.queryForList("SELECT DISTINCT tier FROM seat_template WHERE screen_id = ?",
                    String.class, show.screenId());
            if (tiers.isEmpty()) {
                throw new ApiException(404, "SCREEN_NOT_FOUND");
            }
            if (!show.prices().keySet().equals(Set.copyOf(tiers))
                    || show.prices().values().stream().anyMatch(p -> p < 100 || p > MAX_PRICE)) {
                throw new ApiException(400, "INVALID_PRICES");
            }
            if (count("SELECT count(*) FROM movie WHERE movie_id = ?", show.movieId()) == 0) {
                throw new ApiException(404, "MOVIE_NOT_FOUND");
            }
            Instant now = clock.instant();
            if (!show.startsAt().minus(cutoff).isAfter(now) || show.startsAt().isAfter(now.plus(Duration.ofDays(60)))) {
                throw new ApiException(400, "START_OUT_OF_RANGE");
            }
            if (count("SELECT count(*) FROM show WHERE screen_id = ? AND starts_at > ? AND starts_at < ?",
                    show.screenId(), Timestamp.from(show.startsAt().minus(GAP)),
                    Timestamp.from(show.startsAt().plus(GAP))) > 0) {
                throw new ApiException(409, "SCREEN_BUSY");
            }
            int inserted = jdbc.update("INSERT INTO show (show_id, movie_id, screen_id, starts_at, booking_cutoff, hot) "
                    + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", show.showId(), show.movieId(),
                    show.screenId(), Timestamp.from(show.startsAt()), Timestamp.from(show.startsAt().minus(cutoff)),
                    show.hot());
            if (inserted == 0) {
                throw new ApiException(409, "IDEMPOTENCY_KEY_REUSED");
            }
            show.prices().forEach((tier, price) -> jdbc.update(
                    "INSERT INTO show_price (show_id, tier, price_paise) VALUES (?, ?, ?)", show.showId(), tier, price));
            List<String> seats = jdbc.queryForList("SELECT seat_id FROM seat_template WHERE screen_id = ? "
                    + "ORDER BY row_label, seat_number", String.class, show.screenId());
            outbox.add(new EventDraft("ShowUpserted", show.showId().toString(), admin, null,
                    ShowSeeder.payload(show.showId(), show.hot(), seats)), ShowSeeder.TOPIC, show.showId().toString());
        });
    }

    /**
     * Held to the end of the caller's transaction, by everything that adds a show: without it two writers could each
     * find the screen free, the other's row not yet committed.
     */
    static void lockScreen(JdbcTemplate jdbc, String screenId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))::text", String.class,
                "screen:" + screenId);
    }

    /** A repeat of the same request is fine; the same key for another show is not. */
    private void requireSame(NewShow show) {
        Map<String, Long> prices = new HashMap<>();
        jdbc.query("SELECT tier, price_paise FROM show_price WHERE show_id = ?",
                rs -> {
                    prices.put(rs.getString("tier"), rs.getLong("price_paise"));
                }, show.showId());
        boolean same = count("SELECT count(*) FROM show WHERE show_id = ? AND movie_id = ? AND screen_id = ? "
                + "AND starts_at = ? AND hot = ?", show.showId(), show.movieId(), show.screenId(),
                Timestamp.from(show.startsAt()), show.hot()) == 1 && prices.equals(show.prices());
        if (!same) {
            throw new ApiException(409, "IDEMPOTENCY_KEY_REUSED");
        }
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }
}
