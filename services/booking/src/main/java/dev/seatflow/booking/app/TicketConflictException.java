package dev.seatflow.booking.app;

import dev.seatflow.platform.inbox.ImpossibleEventException;
import java.util.UUID;

/**
 * Seat says this booking owns the seats, but another booking still has a live ticket for one of them. The confirming
 * transaction is rolled back, so the booking stays {@code CONFIRMING_SEATS} and is never CONFIRMED without tickets.
 * No retry can fix it: a consumer dead-letters the event, the confirm step stops and alerts.
 */
public class TicketConflictException extends ImpossibleEventException {

    public TicketConflictException(UUID bookingId) {
        super("a live ticket of another booking exists for a seat of booking " + bookingId);
    }
}
