package dev.seatflow.booking.ticket;

import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Issues one {@code UNUSED} ticket per seat of a booking (B14). It joins the confirming transaction (MANDATORY), so
 * tickets exist exactly when the booking row says CONFIRMED. Ticket ids are random UUIDs. It is idempotent: a seat
 * that already has a ticket keeps it, so a retried confirm cannot fail or double-issue.
 */
@Service
public class TicketIssuer {

    private final BookingStore bookings;
    private final TicketStore tickets;

    public TicketIssuer(BookingStore bookings, TicketStore tickets) {
        this.bookings = bookings;
        this.tickets = tickets;
    }

    /** The ticket ids of the booking, by seat. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> issue(Booking booking) {
        List<String> seats = bookings.seatIds(booking.bookingId());
        if (seats.isEmpty()) {
            throw new IllegalStateException("booking " + booking.bookingId() + " has no seats to issue tickets for");
        }
        for (String seat : seats) {
            tickets.insert(UUID.randomUUID(), booking.bookingId(), booking.showId(), seat);
        }
        return tickets.ids(booking.bookingId());
    }
}
