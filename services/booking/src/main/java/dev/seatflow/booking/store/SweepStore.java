package dev.seatflow.booking.store;

import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Sweep;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Which bookings a sweep has to look at, and the claim on them. Every time comparison uses the database clock
 * ({@code now()}), so all replicas agree on when a deadline passed. A claim is one statement: it skips bookings another
 * transaction has locked and bookings claimed or backed off until later, so replicas take disjoint work. Work is taken
 * in the order it became due, whether it failed before or not: a booking that keeps failing is moved later by its
 * back-off, so it neither fills the batch nor is retried every tick, and once due again nothing that became due after it
 * goes first. The booking row itself is not written.
 */
@Repository
public class SweepStore {

    /**
     * One claimed booking. {@code failures} counts the consecutive failed attempts before this one; {@code dueAt} is its
     * place in the order, which {@link #handBack} restores.
     */
    public record Due(UUID bookingId, BookingStatus status, int failures, String correlationId, String traceId,
            OffsetDateTime dueAt) {
    }

    /** A sweep's condition and the moment a booking became due, each with the sweep's duration as one parameter. */
    private record Query(String condition, String dueAt) {
    }

    private static Query query(Sweep sweep) {
        return switch (sweep) {
            // ? = flag lead
            case FLAG_LEAD -> new Query("b.status IN ('AWAITING_PAYMENT','CONFIRMING_SEATS') AND b.seat_flagged_at IS NULL "
                    + "AND b.payment_requested_at IS NOT NULL "
                    + "AND now() >= b.reserved_until - ? * interval '1 millisecond'",
                    "b.reserved_until - ? * interval '1 millisecond'");
            // ? = reservation hard cap minus its margin
            case UNKNOWN_DEADLINE -> new Query("b.status = 'PAYMENT_UNKNOWN' "
                    + "AND now() >= b.reserved_until + ? * interval '1 millisecond'",
                    "b.reserved_until + ? * interval '1 millisecond'");
            // ? = grace after the reservation ended
            case UNPAID_EXPIRY -> new Query("b.status = 'AWAITING_PAYMENT' AND b.payment_requested_at IS NULL "
                    + "AND now() > b.reserved_until + ? * interval '1 millisecond'",
                    "b.reserved_until + ? * interval '1 millisecond'");
            // ? = zero: the deadline was fixed when the booking was made
            case RESERVE_DEADLINE -> new Query("b.status IN ('PENDING','RESERVING_SEATS') "
                    + "AND now() >= b.reserve_deadline + ? * interval '1 millisecond'",
                    "b.reserve_deadline + ? * interval '1 millisecond'");
            // ? = how long an event may take before Payment is asked
            case MISSING_EVENT -> new Query("b.status IN ('AWAITING_PAYMENT','PAYMENT_UNKNOWN') "
                    + "AND b.payment_requested_at < now() - ? * interval '1 millisecond'",
                    "b.payment_requested_at + ? * interval '1 millisecond'");
            // ? = how long the booking row has been untouched. A cancelled booking owes nothing once its refund is
            // settled, and never had anything to wait for if the decision refunds nothing
            case REFUND_OBLIGATION -> new Query("(b.status IN ('COMPENSATING','REFUND_PENDING') "
                    + "OR (b.status IN ('CANCELLATION_PENDING','CANCELLED') AND b.refund_status IS DISTINCT FROM 'SETTLED' "
                    + "AND (b.cancellation->>'" + BookingStore.CANCELLATION_REFUND_KEY + "')::bigint > 0)) "
                    + "AND b.updated_at < now() - ? * interval '1 millisecond'",
                    "b.updated_at + ? * interval '1 millisecond'");
            // ? = zero. CONFIRMING_SEATS is not taken: its confirm finishes and the booking is found as CONFIRMED
            case SHOW_CANCELLED -> new Query("b.status IN ('AWAITING_PAYMENT','PAYMENT_UNKNOWN','CONFIRMED') "
                    + "AND EXISTS (SELECT 1 FROM cancelled_show c WHERE c.show_id = b.show_id "
                    + "AND now() >= c.cancelled_at + ? * interval '1 millisecond')",
                    "(SELECT c.cancelled_at + ? * interval '1 millisecond' FROM cancelled_show c "
                    + "WHERE c.show_id = b.show_id)");
        };
    }

    private final JdbcTemplate jdbc;

    public SweepStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims up to {@code limit} bookings the sweep is due for and keeps them from being claimed again for
     * {@code lease}. The longest due come first: since the last look's {@code next_at}, or since the booking became due.
     */
    public List<Due> claim(Sweep sweep, Duration age, Duration lease, int limit) {
        Query q = query(sweep);
        return jdbc.query("WITH due AS ("
                + "SELECT b.booking_id, b.status, b.correlation_id, b.trace_id, "
                + "coalesce(s.next_at, " + q.dueAt() + ") AS due_at FROM booking b "
                + "LEFT JOIN sweep_state s ON s.booking_id = b.booking_id AND s.sweep = ? "
                + "WHERE " + q.condition() + " AND (s.next_at IS NULL OR s.next_at <= now()) "
                + "ORDER BY due_at LIMIT ? "
                + "FOR NO KEY UPDATE OF b SKIP LOCKED), "
                + "claimed AS ("
                + "INSERT INTO sweep_state (booking_id, sweep, next_at) "
                + "SELECT booking_id, ?, now() + ? * interval '1 millisecond' FROM due "
                + "ON CONFLICT (booking_id, sweep) DO UPDATE SET next_at = EXCLUDED.next_at "
                + "WHERE sweep_state.next_at <= now() RETURNING booking_id, failures) "
                + "SELECT d.booking_id, d.status, c.failures, d.correlation_id, d.trace_id, d.due_at "
                + "FROM due d JOIN claimed c USING (booking_id) ORDER BY d.due_at",
                (rs, n) -> new Due(rs.getObject("booking_id", UUID.class), BookingStatus.valueOf(rs.getString("status")),
                        rs.getInt("failures"), rs.getString("correlation_id"), rs.getString("trace_id"),
                        rs.getObject("due_at", OffsetDateTime.class)),
                age.toMillis(), sweep.name(), age.toMillis(), limit, sweep.name(), lease.toMillis());
    }

    /**
     * Gives up a claim without having looked at the booking: it is due since the same moment as before, so what became
     * due after it (also what was looked at meanwhile) does not go first. The failure count is untouched.
     */
    public void handBack(Due due, Sweep sweep) {
        jdbc.update("UPDATE sweep_state SET next_at = ? WHERE booking_id = ? AND sweep = ?", due.dueAt(),
                due.bookingId(), sweep.name());
    }

    /** The sweep did what it had to: forget the claim. */
    public void done(UUID bookingId, Sweep sweep) {
        jdbc.update("DELETE FROM sweep_state WHERE booking_id = ? AND sweep = ?", bookingId, sweep.name());
    }

    /**
     * Look again after as long as the booking has been untouched, kept between {@code min} and {@code max}: looks at an
     * unchanged booking are then twice as far apart each time, up to {@code max}, and a change starts over.
     */
    public void laterByAge(UUID bookingId, Sweep sweep, int failures, Duration min, Duration max) {
        jdbc.update("UPDATE sweep_state s SET failures = ?, next_at = clock_timestamp() + least(greatest("
                + "clock_timestamp() - b.updated_at, ? * interval '1 millisecond'), ? * interval '1 millisecond') "
                + "FROM booking b WHERE b.booking_id = s.booking_id AND s.booking_id = ? AND s.sweep = ?",
                failures, min.toMillis(), max.toMillis(), bookingId, sweep.name());
    }

    /** Look again after {@code delay}; {@code failures} is the count to remember (0 after a good look). */
    public void later(UUID bookingId, Sweep sweep, int failures, Duration delay) {
        jdbc.update("UPDATE sweep_state SET failures = ?, next_at = clock_timestamp() + ? * interval '1 millisecond' "
                + "WHERE booking_id = ? AND sweep = ?", failures, delay.toMillis(), bookingId, sweep.name());
    }
}
