package dev.seatflow.booking.ticket;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The {@code ticket} table (RFC 0002 section 5.7): {@code UNUSED} -> {@code VOID}. Nothing redeems a ticket. */
@Repository
public class TicketStore {

    /** One ticket as stored; the signed token is computed on demand, never kept. */
    public record Ticket(UUID ticketId, String seatId) {
    }

    private final JdbcTemplate jdbc;

    public TicketStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts an {@code UNUSED} ticket; answers false when the booking already has one for this seat. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean insert(UUID ticketId, UUID bookingId, String showId, String seatId) {
        return jdbc.update("INSERT INTO ticket (ticket_id, booking_id, show_id, seat_id, status) "
                + "VALUES (?, ?, ?, ?, 'UNUSED') ON CONFLICT (booking_id, seat_id) DO NOTHING",
                ticketId, bookingId, showId, seatId) == 1;
    }

    /** The booking's tickets that can still be shown ({@code UNUSED}), by seat. */
    public List<Ticket> unused(UUID bookingId) {
        return jdbc.query("SELECT ticket_id, seat_id FROM ticket WHERE booking_id = ? AND status = 'UNUSED' "
                + "ORDER BY seat_id", (rs, n) -> new Ticket(rs.getObject("ticket_id", UUID.class),
                        rs.getString("seat_id")), bookingId);
    }

    /** Every ticket of the booking whatever its status, by seat (the ids {@code issue} reports). */
    public List<UUID> ids(UUID bookingId) {
        return jdbc.queryForList("SELECT ticket_id FROM ticket WHERE booking_id = ? ORDER BY seat_id", UUID.class,
                bookingId);
    }

    /**
     * Voids every {@code UNUSED} ticket of the booking and answers how many changed (cancellation, B17). It runs
     * inside the caller's transaction, under the booking row lock, so a cancel and its tickets commit together.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int voidAll(UUID bookingId) {
        return jdbc.update("UPDATE ticket SET status = 'VOID' WHERE booking_id = ? AND status = 'UNUSED'", bookingId);
    }
}
