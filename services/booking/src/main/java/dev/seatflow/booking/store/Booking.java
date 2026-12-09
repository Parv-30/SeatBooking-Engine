package dev.seatflow.booking.store;

import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Facts;
import java.time.Instant;
import java.util.UUID;

/**
 * A locked read of one booking row. {@code status} and {@code version} are what {@code BookingStore.move} guards on.
 * Contact details and the card token are deliberately not here: PII and tokens are read only where needed.
 */
public record Booking(UUID bookingId, String userId, String showId, long showVersion, Instant showStartsAt,
        BookingStatus status, long version, long amountPaise, String currency, String holdId,
        long fencingGeneration, long fencingCounter, Instant reserveDeadline, Instant reservedUntil, Instant payBy,
        Instant paymentRequestedAt, Instant seatFlaggedAt, UUID paymentId, Instant paymentSettledAt,
        String correlationId, String traceId) {

    /** The facts the grid's conditional cells need, read from the same row as the status. */
    public Facts facts() {
        return new Facts(paymentRequestedAt != null, paymentSettledAt != null);
    }
}
