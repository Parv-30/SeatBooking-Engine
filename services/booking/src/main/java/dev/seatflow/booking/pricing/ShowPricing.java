package dev.seatflow.booking.pricing;

import java.time.Instant;
import java.util.Map;

/**
 * What Booking needs to price and accept a booking for one show (RFC 0002 section 4.2). All money is integer paise.
 * {@code tiers} maps a tier name to its price per seat, {@code seatTiers} maps a seat id to its tier.
 */
public record ShowPricing(long showVersion, String status, Instant startsAtUtc, String venueTz, String currency,
        Map<String, Long> tiers, Map<String, String> seatTiers) {

    public static final String ON_SALE = "ON_SALE";

    public ShowPricing {
        tiers = Map.copyOf(tiers);
        seatTiers = Map.copyOf(seatTiers);
    }

    public boolean onSale() {
        return ON_SALE.equals(status);
    }
}
