package dev.seatflow.catalog.api;

import dev.seatflow.catalog.show.SeedPlan;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

/** Read queries over the Catalog tables. Lists hold only shows that can still be booked: not cancelled. */
@Repository
public class BrowseQueries {

    private static final String ATTRIBUTION =
            "This product uses the TMDB API but is not endorsed or certified by TMDB.";
    private static final String POSTER_BASE = "https://image.tmdb.org/t/p/w500";

    private static final String FROM = " FROM show s JOIN movie m ON m.movie_id = s.movie_id "
            + "JOIN screen sc ON sc.screen_id = s.screen_id JOIN venue v ON v.venue_id = sc.venue_id ";
    private static final String MOVIE_COLUMNS = "m.movie_id, m.source, m.title, m.overview, m.language, m.genres, "
            + "m.runtime_minutes, m.release_date, m.poster_path";
    private static final String SHOW_COLUMNS = "s.show_id, s.show_version, s.movie_id, m.title, m.source, "
            + "m.poster_path, v.venue_id, v.name AS venue_name, v.city, v.timezone, sc.name AS screen_name, s.starts_at, s.hot, "
            + "(SELECT min(price_paise) FROM show_price p WHERE p.show_id = s.show_id) AS min_price, "
            + "(SELECT max(price_paise) FROM show_price p WHERE p.show_id = s.show_id) AS max_price";

    public record MovieView(UUID movieId, String title, String overview, String language, List<String> genres,
            Integer runtimeMinutes, LocalDate releaseDate, String posterUrl) {}

    public record ShowView(UUID showId, long showVersion, UUID movieId, String movieTitle, String venueId,
            String venueName, String city, String venueTz, String screenName, Instant startsAt, boolean hot,
            String currency, long minPricePaise, long maxPricePaise, String posterUrl) {}

    public record ShowDetail(ShowView show, Map<String, Long> prices, List<SeedPlan.Seat> seats,
            String attribution, boolean cancelled) {}

    public record MovieDetail(MovieView movie, String attribution) {}

    public record Page<T>(List<T> items, int page, int size, boolean hasMore, String attribution) {}

    /** A row together with where its movie came from, which decides the attribution. */
    record Sourced<T>(T view, String source) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public BrowseQueries(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Page<MovieView> movies(SearchFilter f) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT DISTINCT " + MOVIE_COLUMNS + FROM + where(f, args)
                + " ORDER BY m.title, m.movie_id LIMIT ? OFFSET ?";
        paging(f, args);
        return page(jdbc.query(sql, (rs, i) -> movie(rs), args.toArray()), f.page(), f.size());
    }

    public Optional<MovieDetail> movie(UUID id) {
        return jdbc.query("SELECT " + MOVIE_COLUMNS + " FROM movie m WHERE m.movie_id = ?", (rs, i) -> movie(rs), id)
                .stream().findFirst()
                .map(row -> new MovieDetail(row.view(), attribution(row.source())));
    }

    public Page<ShowView> shows(SearchFilter f) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT " + SHOW_COLUMNS + FROM + where(f, args) + " ORDER BY s.starts_at, s.show_id "
                + "LIMIT ? OFFSET ?";
        paging(f, args);
        return page(jdbc.query(sql, (rs, i) -> show(rs), args.toArray()), f.page(), f.size());
    }

    /** Also past the booking cutoff: a link to a show keeps working. */
    public Optional<ShowDetail> show(UUID id) {
        record Found(Sourced<ShowView> row, boolean cancelled) {}
        return jdbc.query("SELECT " + SHOW_COLUMNS + ", s.cancelled_at IS NOT NULL AS cancelled" + FROM
                + " WHERE s.show_id = ?", (rs, i) -> new Found(show(rs), rs.getBoolean("cancelled")), id)
                .stream().findFirst()
                .map(found -> {
                    Sourced<ShowView> row = found.row();
                    Map<String, Long> prices = new LinkedHashMap<>();
                    jdbc.query("SELECT tier, price_paise FROM show_price WHERE show_id = ? ORDER BY price_paise DESC",
                            (RowCallbackHandler) rs -> prices.put(rs.getString(1), rs.getLong(2)), id);
                    List<SeedPlan.Seat> seats = jdbc.query("SELECT t.seat_id, t.row_label, t.seat_number, t.tier "
                            + "FROM seat_template t JOIN show s ON s.screen_id = t.screen_id WHERE s.show_id = ? "
                            + "ORDER BY t.row_label, t.seat_number",
                            (rs, i) -> new SeedPlan.Seat(rs.getString(1), rs.getString(2), rs.getInt(3),
                                    rs.getString(4)), id);
                    return new ShowDetail(row.view(), prices, seats, attribution(row.source()), found.cancelled());
                });
    }

    public List<String> cities() {
        return jdbc.queryForList("SELECT DISTINCT city FROM venue ORDER BY city", String.class);
    }

    /** {@code rows} holds one more than {@code size} when there is a next page. */
    static <T> Page<T> page(List<Sourced<T>> rows, int page, int size) {
        List<Sourced<T>> shown = rows.subList(0, Math.min(size, rows.size()));
        String attribution = shown.stream().anyMatch(r -> "TMDB".equals(r.source())) ? ATTRIBUTION : null;
        return new Page<>(shown.stream().map(Sourced::view).toList(), page, size, rows.size() > size, attribution);
    }

    private static String attribution(String source) {
        return "TMDB".equals(source) ? ATTRIBUTION : null;
    }

    private static void paging(SearchFilter f, List<Object> args) {
        args.add(f.size() + 1);
        args.add((long) f.page() * f.size());
    }

    private String where(SearchFilter f, List<Object> args) {
        StringBuilder sql = new StringBuilder(" WHERE s.booking_cutoff > ? AND s.cancelled_at IS NULL");
        args.add(Timestamp.from(clock.instant()));
        if (f.q() != null && !f.q().isBlank()) {
            String query = f.tsQuery();
            if (query.isEmpty()) {
                sql.append(" AND false");
            } else {
                sql.append(" AND to_tsvector('simple', m.title) @@ to_tsquery('simple', ?)");
                args.add(query);
            }
        }
        if (f.city() != null) {
            sql.append(" AND lower(v.city) = lower(?)");
            args.add(f.city());
        }
        if (f.date() != null) {
            sql.append(" AND (s.starts_at AT TIME ZONE v.timezone)::date = ?");
            args.add(f.date());
        }
        if (f.genre() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM unnest(m.genres) g WHERE lower(g) = lower(?))");
            args.add(f.genre());
        }
        if (f.language() != null) {
            sql.append(" AND m.language = lower(?)");
            args.add(f.language());
        }
        if (f.minPricePaise() != null || f.maxPricePaise() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM show_price p WHERE p.show_id = s.show_id "
                    + "AND p.price_paise BETWEEN ? AND ?)");
            args.add(f.minPricePaise() == null ? 0L : f.minPricePaise());
            args.add(f.maxPricePaise() == null ? Long.MAX_VALUE : f.maxPricePaise());
        }
        if (f.movieId() != null) {
            sql.append(" AND s.movie_id = ?");
            args.add(f.movieId());
        }
        return sql.toString();
    }

    private static Sourced<MovieView> movie(ResultSet rs) throws SQLException {
        return new Sourced<>(new MovieView(rs.getObject("movie_id", UUID.class), rs.getString("title"),
                rs.getString("overview"), rs.getString("language"),
                List.of((String[]) rs.getArray("genres").getArray()),
                rs.getObject("runtime_minutes", Integer.class), rs.getObject("release_date", LocalDate.class),
                posterUrl(rs)), rs.getString("source"));
    }

    private static Sourced<ShowView> show(ResultSet rs) throws SQLException {
        return new Sourced<>(new ShowView(rs.getObject("show_id", UUID.class), rs.getLong("show_version"),
                rs.getObject("movie_id", UUID.class), rs.getString("title"), rs.getString("venue_id"),
                rs.getString("venue_name"), rs.getString("city"), rs.getString("timezone"),
                rs.getString("screen_name"), rs.getTimestamp("starts_at").toInstant(), rs.getBoolean("hot"), "INR",
                rs.getLong("min_price"), rs.getLong("max_price"), posterUrl(rs)), rs.getString("source"));
    }

    private static String posterUrl(ResultSet rs) throws SQLException {
        String path = rs.getString("poster_path");
        return path == null ? null : POSTER_BASE + path;
    }
}
