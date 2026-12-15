package dev.seatflow.catalog.api;

import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.security.AccessRule;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** What Booking needs to price a show (RFC 0002 section 4.2). The fields are those of Booking's ShowPricing. */
@RestController
public class PricingController {

    public record Pricing(long showVersion, String status, Instant startsAtUtc, String venueTz, String currency,
            Map<String, Long> tiers, Map<String, String> seatTiers, String movieTitle, String venueName,
            String screenName) {}

    private record Head(long version, Instant startsAt, Instant cutoff, String venueTz, String screenId,
            String movieTitle, String venueName, String screenName, boolean cancelled) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public PricingController(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Bean
    static AccessRule bookingOnly() {
        return AccessRule.callers(null, "/internal/v1/shows/*/pricing", "seatflow-booking");
    }

    @GetMapping("/internal/v1/shows/{showId}/pricing")
    public Pricing pricing(@PathVariable("showId") String showId) {
        UUID id = parse(showId);
        Head head = jdbc.query("SELECT s.show_version, s.starts_at, s.booking_cutoff, v.timezone, s.screen_id, "
                + "m.title, v.name, sc.name, s.cancelled_at IS NOT NULL FROM show s JOIN movie m ON m.movie_id = s.movie_id "
                + "JOIN screen sc ON sc.screen_id = s.screen_id JOIN venue v ON v.venue_id = sc.venue_id "
                + "WHERE s.show_id = ?",
                (rs, i) -> new Head(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant(),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                        rs.getBoolean(9)), id)
                .stream().findFirst().orElseThrow(() -> new ApiException(404, "SHOW_NOT_FOUND"));
        Map<String, Long> tiers = new HashMap<>();
        jdbc.query("SELECT tier, price_paise FROM show_price WHERE show_id = ?",
                (RowCallbackHandler) rs -> tiers.put(rs.getString(1), rs.getLong(2)), id);
        Map<String, String> seats = new LinkedHashMap<>();
        jdbc.query("SELECT seat_id, tier FROM seat_template WHERE screen_id = ? ORDER BY row_label, seat_number",
                (RowCallbackHandler) rs -> seats.put(rs.getString(1), rs.getString(2)), head.screenId());
        String status = head.cancelled() ? "CANCELLED" : status(clock.instant(), head.cutoff());
        return new Pricing(head.version(), status, head.startsAt(), head.venueTz(),
                "INR", tiers, seats, head.movieTitle(), head.venueName(), head.screenName());
    }

    static String status(Instant now, Instant cutoff) {
        return now.isBefore(cutoff) ? "ON_SALE" : "CLOSED";
    }

    private static UUID parse(String showId) {
        try {
            return UUID.fromString(showId);
        } catch (IllegalArgumentException e) {
            throw new ApiException(404, "SHOW_NOT_FOUND");
        }
    }
}
