package dev.seatflow.payment.store;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The booking tombstone: once written, no charge is ever created or sent for the booking. */
@Repository
public class BookingFlagStore {

    private final JdbcTemplate jdbc;

    public BookingFlagStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean exists(UUID bookingId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM booking_flag WHERE booking_id = ?)", Boolean.class, bookingId));
    }

    public Optional<UUID> paymentId(UUID bookingId) {
        return jdbc.query("SELECT payment_id FROM booking_flag WHERE booking_id = ?",
                (rs, n) -> rs.getObject("payment_id", UUID.class), bookingId).stream().findFirst();
    }

    /**
     * Writes the tombstone, keeping the first reason and payment id of an existing one.
     *
     * @param paymentId the booking's payment id, or a fresh random id when it has no payment row
     * @return the payment id stored in the flag
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID upsert(UUID bookingId, String reason, UUID paymentId) {
        jdbc.update("INSERT INTO booking_flag (booking_id, reason, payment_id) VALUES (?, ?, ?) "
                + "ON CONFLICT (booking_id) DO NOTHING", bookingId, reason, paymentId);
        return paymentId(bookingId).orElseThrow();
    }
}
