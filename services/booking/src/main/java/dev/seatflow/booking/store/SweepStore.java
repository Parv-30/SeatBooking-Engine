package dev.seatflow.booking.store;

import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Sweep;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Which bookings a sweep has to look at, and the claim on them. Every time comparison uses the database clock
 * ({@code now()}), so all replicas agree on when a deadline passed. A claim is one statement: it skips bookings another
 * transaction has locked and bookings claimed or backed off until later, so replicas take disjoint work and a booking
 * that keeps failing neither fills the batch nor is retried every tick. The booking row itself is not written.
 */
@Repository
public class SweepStore {

    /** One claimed booking. {@code failures} counts the consecutive failed attempts before this one. */
    public record Due(UUID bookingId, BookingStatus status, int failures, String correlationId, String traceId) {
    }

    /** The condition of a sweep with one duration parameter, and the column that says how long it has been due. */
    private record Query(String condition, String since) {
    }

    private static Query query(Sweep sweep) {
        return switch (sweep) {
            // ? = flag lead
            case FLAG_LEAD -> new Query("b.status IN ('AWAITING_PAYMENT','CONFIRMING_SEATS') AND b.seat_flagged_at IS NULL "
                    + "AND b.payment_requested_at IS NOT NULL "
                    + "AND now() >= b.reserved_until - ? * interval '1 millisecond'", "b.reserved_until");
            // ? = reservation hard cap minus its margin
            case UNKNOWN_DEADLINE -> new Query("b.status = 'PAYMENT_UNKNOWN' "
                    + "AND now() >= b.reserved_until + ? * interval '1 millisecond'", "b.reserved_until");
            // ? = grace after the reservation ended
            case UNPAID_EXPIRY -> new Query("b.status = 'AWAITING_PAYMENT' AND b.payment_requested_at IS NULL "
                    + "AND now() > b.reserved_until + ? * interval '1 millisecond'", "b.reserved_until");
            // ? = zero: the deadline was fixed when the booking was made
            case RESERVE_DEADLINE -> new Query("b.status IN ('PENDING','RESERVING_SEATS') "
                    + "AND now() >= b.reserve_deadline + ? * interval '1 millisecond'", "b.reserve_deadline");
            // ? = how long an event may take before Payment is asked
            case MISSING_EVENT -> new Query("b.status IN ('AWAITING_PAYMENT','PAYMENT_UNKNOWN') "
                    + "AND b.payment_requested_at < now() - ? * interval '1 millisecond'", "b.payment_requested_at");
        };
    }

    private final JdbcTemplate jdbc;

    public SweepStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims up to {@code limit} bookings the sweep is due for and keeps them from being claimed again for
     * {@code lease}. Bookings without a failure come first, then by how long they have waited.
     */
    public List<Due> claim(Sweep sweep, Duration age, Duration lease, int limit) {
        Query q = query(sweep);
        return jdbc.query("WITH due AS ("
                + "SELECT b.booking_id, b.status, b.correlation_id, b.trace_id FROM booking b "
                + "LEFT JOIN sweep_state s ON s.booking_id = b.booking_id AND s.sweep = ? "
                + "WHERE " + q.condition() + " AND (s.next_at IS NULL OR s.next_at <= now()) "
                + "ORDER BY coalesce(s.failures, 0) > 0, coalesce(s.next_at, " + q.since() + ") LIMIT ? "
                + "FOR NO KEY UPDATE OF b SKIP LOCKED), "
                + "claimed AS ("
                + "INSERT INTO sweep_state (booking_id, sweep, next_at) "
                + "SELECT booking_id, ?, now() + ? * interval '1 millisecond' FROM due "
                + "ON CONFLICT (booking_id, sweep) DO UPDATE SET next_at = EXCLUDED.next_at "
                + "WHERE sweep_state.next_at <= now() RETURNING booking_id, failures) "
                + "SELECT d.booking_id, d.status, c.failures, d.correlation_id, d.trace_id "
                + "FROM due d JOIN claimed c USING (booking_id)",
                (rs, n) -> new Due(rs.getObject("booking_id", UUID.class), BookingStatus.valueOf(rs.getString("status")),
                        rs.getInt("failures"), rs.getString("correlation_id"), rs.getString("trace_id")),
                sweep.name(), age.toMillis(), limit, sweep.name(), lease.toMillis());
    }

    /** The sweep did what it had to: forget the claim. */
    public void done(UUID bookingId, Sweep sweep) {
        jdbc.update("DELETE FROM sweep_state WHERE booking_id = ? AND sweep = ?", bookingId, sweep.name());
    }

    /** Look again after {@code delay}; {@code failures} is the count to remember (0 after a good look). */
    public void later(UUID bookingId, Sweep sweep, int failures, Duration delay) {
        jdbc.update("UPDATE sweep_state SET failures = ?, next_at = clock_timestamp() + ? * interval '1 millisecond' "
                + "WHERE booking_id = ? AND sweep = ?", failures, delay.toMillis(), bookingId, sweep.name());
    }
}
