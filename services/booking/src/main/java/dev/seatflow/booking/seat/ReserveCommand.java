package dev.seatflow.booking.seat;

import java.time.Instant;
import java.util.UUID;

/** The body of {@code POST /internal/v1/reservations}: exactly these fields (Seat rejects unknown ones). */
public record ReserveCommand(UUID bookingId, String showId, String holdId, String userId, long showVersion,
        long generation, long counter, Instant deadline) {
}
