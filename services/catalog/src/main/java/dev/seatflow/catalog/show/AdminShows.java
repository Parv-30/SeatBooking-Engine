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
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A show added or cancelled by hand. A new one is insert-only like the seeded ones; the request's key is its id. */
@Component
public class AdminShows {

    public record ScreenOption(String screenId, String screenName, String venueName, String city, String timezone,
            List<String> tiers) {}

    public record NewShow(UUID showId, UUID movieId, String screenId, Instant startsAt, boolean hot,
            Map<String, Long> prices) {}

    /** A show that has not started, as the console lists it. */
    public record ListedShow(UUID showId, String movieTitle, String venueName, String screenName, String venueTz,
            Instant startsAt, boolean cancelled) {}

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

    /** The shows of one day (in the venue's time) that have not started, cancelled ones included. */
    public List<ListedShow> upcoming(LocalDate day) {
        return jdbc.query("SELECT s.show_id, m.title, v.name AS venue, sc.name AS screen, v.timezone, s.starts_at, "
                + "s.cancelled_at IS NOT NULL AS cancelled FROM show s JOIN movie m ON m.movie_id = s.movie_id "
                + "JOIN screen sc ON sc.screen_id = s.screen_id JOIN venue v ON v.venue_id = sc.venue_id "
                + "WHERE s.starts_at > ? AND (s.starts_at AT TIME ZONE v.timezone)::date = ? "
                + "ORDER BY s.starts_at, s.show_id LIMIT 200",
                (rs, n) -> new ListedShow(rs.getObject("show_id", UUID.class), rs.getString("title"),
                        rs.getString("venue"), rs.getString("screen"), rs.getString("timezone"),
                        rs.getTimestamp("starts_at").toInstant(), rs.getBoolean("cancelled")),
                Timestamp.from(clock.instant()), day);
    }

    /**
     * Cancels a show that has not started and tells the other services. Repeating it changes nothing but sends the event
     * again, with the same version: the operator's answer to a lost one.
     */
    public void cancel(UUID showId, String reason, Actor admin) {
        tx.executeWithoutResult(status -> {
            var row = jdbc.queryForList(
                    "SELECT starts_at, cancelled_at, show_version FROM show WHERE show_id = ? FOR UPDATE", showId)
                    .stream().findFirst().orElseThrow(() -> new ApiException(404, "SHOW_NOT_FOUND"));
            long version = ((Number) row.get("show_version")).longValue();
            if (row.get("cancelled_at") == null) {
                if (!((Timestamp) row.get("starts_at")).toInstant().isAfter(clock.instant())) {
                    throw new ApiException(409, "SHOW_STARTED");
                }
                version++;
                jdbc.update("UPDATE show SET cancelled_at = ?, show_version = ? WHERE show_id = ?",
                        Timestamp.from(clock.instant()), version, showId);
            }
            outbox.add(new EventDraft("ShowCancelled", showId.toString(), admin, null,
                    ShowSeeder.cancelledPayload(showId, version, reason)), ShowSeeder.TOPIC, showId.toString());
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
