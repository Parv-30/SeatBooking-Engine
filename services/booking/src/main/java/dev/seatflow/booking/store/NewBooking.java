package dev.seatflow.booking.store;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Everything {@code BookingStore.create} writes for B1. Contact details are PII (ticket mail only) and out of
 * {@code toString}. Prices are integer paise, computed server-side.
 */
public record NewBooking(UUID bookingId, String userId, String contactName, String contactEmail, String showId,
        long showVersion, Instant showStartsAt, String venueTz, long amountPaise, String currency, String holdId,
        long fencingGeneration, long fencingCounter, String policySlabsJson, UUID policyId, int policyVersion,
        String idempotencyKey, String requestHash, String correlationId, String traceId, List<SeatLine> seats,
        String movieTitle, String venueName, String screenName) {

    @Override
    public String toString() {
        return "NewBooking[bookingId=" + bookingId + "]";
    }
}
