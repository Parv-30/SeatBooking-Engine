package dev.seatflow.booking.pricing;

import java.time.Instant;
import java.util.Map;

/**
 * What Booking needs to price and accept a booking for one show (RFC 0002 section 4.2). All money is integer paise.
 * {@code tiers} maps a tier name to its price per seat, {@code seatTiers} maps a seat id to its tier. The names of
 * the movie, venue and screen are only printed on the ticket mail: null when the catalog gives none.
 */
public record ShowPricing(long showVersion, String status, Instant startsAtUtc, String venueTz, String currency,
        Map<String, Long> tiers, Map<String, String> seatTiers, String movieTitle, String venueName,
        String screenName) {

    public static final String ON_SALE = "ON_SALE";
    private static final int MAX_LABEL = 200;

    public ShowPricing(long showVersion, String status, Instant startsAtUtc, String venueTz, String currency,
            Map<String, Long> tiers, Map<String, String> seatTiers) {
        this(showVersion, status, startsAtUtc, venueTz, currency, tiers, seatTiers, null, null, null);
    }

    public ShowPricing {
        tiers = Map.copyOf(tiers);
        seatTiers = Map.copyOf(seatTiers);
        movieTitle = label(movieTitle);
        venueName = label(venueName);
        screenName = label(screenName);
    }

    /** A name is never a reason to refuse a price: one that is blank or oversized is left out. */
    private static String label(String value) {
        return value == null || value.isBlank() || value.length() > MAX_LABEL ? null : value;
    }

    public boolean onSale() {
        return ON_SALE.equals(status);
    }
}
