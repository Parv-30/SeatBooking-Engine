package dev.seatflow.booking.store;

import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Trigger;
import java.util.Set;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The booking table. Status changes only here, in {@link #move}, from a machine {@link Code}, guarded by
 * {@code status} and {@code version} (optimistic locking, project-rules.md section 8).
 */
@Repository
public class BookingStore {

    private static final String COLUMNS = "booking_id, user_id, show_id, show_version, show_starts_at, status, version, "
            + "amount_paise, currency, hold_id, fencing_generation, fencing_counter, reserve_deadline, reserved_until, "
            + "pay_by, payment_requested_at, seat_flagged_at, payment_id, payment_settled_at, correlation_id, trace_id";

    /**
     * The columns a transition may set next to the status, each with its assignment. The first-wins ones keep the
     * first value ever written; the refund display mirror never moves backwards from SETTLED.
     */
    private static final Map<String, String> SETTABLE = Map.ofEntries(
            Map.entry("status_reason", "status_reason = ?"),
            Map.entry("reserved_until", "reserved_until = coalesce(reserved_until, ?)"),
            Map.entry("pay_by", "pay_by = coalesce(pay_by, ?)"),
            Map.entry("card_token", "card_token = ?"),
            Map.entry("payment_id", "payment_id = coalesce(payment_id, ?)"),
            Map.entry("payment_requested_at", "payment_requested_at = coalesce(payment_requested_at, ?)"),
            Map.entry("seat_flagged_at", "seat_flagged_at = coalesce(seat_flagged_at, ?)"),
            Map.entry("payment_settled_at", "payment_settled_at = coalesce(payment_settled_at, ?)"),
            Map.entry("cancellation", "cancellation = coalesce(cancellation, ?::jsonb)"),
            Map.entry("refund_status", "refund_status = CASE WHEN refund_status = 'SETTLED' THEN refund_status ELSE ? END"));

    private static final Set<String> REFUND_MIRROR = Set.of("REQUESTED", "PENDING", "UNKNOWN", "SETTLED", "FAILED_ESCALATED");

    private static final RowMapper<Booking> ROW = BookingStore::map;

    private final JdbcTemplate jdbc;

    public BookingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Booking map(ResultSet rs, int n) throws SQLException {
        return new Booking(rs.getObject("booking_id", UUID.class), rs.getString("user_id"), rs.getString("show_id"),
                rs.getLong("show_version"), instant(rs, "show_starts_at"), BookingStatus.valueOf(rs.getString("status")),
                rs.getLong("version"), rs.getLong("amount_paise"), rs.getString("currency"), rs.getString("hold_id"),
                rs.getLong("fencing_generation"), rs.getLong("fencing_counter"), instant(rs, "reserve_deadline"),
                instant(rs, "reserved_until"), instant(rs, "pay_by"), instant(rs, "payment_requested_at"),
                instant(rs, "seat_flagged_at"), rs.getObject("payment_id", UUID.class),
                instant(rs, "payment_settled_at"), rs.getString("correlation_id"), rs.getString("trace_id"));
    }

    /** Reads and row-locks a booking for the rest of the transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Booking> lock(UUID bookingId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM booking WHERE booking_id = ? FOR UPDATE", ROW, bookingId)
                .stream().findFirst();
    }

    /**
     * Applies a MOVE {@code code} to the booking it was decided for:
     * {@code UPDATE ... WHERE booking_id = ? AND status = ? AND version = ?}. Answers false when another worker
     * changed the row first (re-read and re-decide). The code is decided again here for {@code trigger} against the
     * booking's own status and facts, so a code that was not decided for this exact row state is refused. {@code columns}
     * are extra columns of the same row, by name; a name outside the allow-list is rejected, so no caller can write
     * status through it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean move(Booking booking, Trigger trigger, Code code, Map<String, Object> columns) {
        BookingStatus to = checkedTarget(booking, trigger, code);
        List<Object> extra = new ArrayList<>();
        String assignments = assignments(columns, extra);
        List<Object> args = new ArrayList<>();
        args.add(to.name());
        args.addAll(extra);
        args.add(booking.bookingId());
        args.add(booking.status().name());
        args.add(booking.version());
        int rows = jdbc.update("UPDATE booking SET status = ?, version = version + 1, updated_at = now()"
                + assignments + " WHERE booking_id = ? AND status = ? AND version = ?", args.toArray());
        return rows == 1;
    }

    /**
     * RFC 5.1: a settlement or mismatch that is stale in CM, RP or RD still records {@code payment_settled_at} once, so
     * a late PaymentFailed cannot take B21. No status or version change, so it cannot lose a race with a move.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markPaymentSettled(UUID bookingId, Instant at) {
        return jdbc.update("UPDATE booking SET payment_settled_at = ?, updated_at = now() "
                + "WHERE booking_id = ? AND payment_settled_at IS NULL",
                OffsetDateTime.ofInstant(at, ZoneOffset.UTC), bookingId) == 1;
    }

    /** The target of {@code code}: a MOVE that is exactly what the machine decides for this booking and trigger. */
    private static BookingStatus checkedTarget(Booking booking, Trigger trigger, Code code) {
        if (!code.isMove()) {
            throw new IllegalArgumentException("only a MOVE changes the status, not " + code.kind());
        }
        Code decided = BookingMachine.decide(booking.status(), trigger, booking.facts());
        if (!decided.equals(code)) {
            throw new IllegalStateException(code + " is not what " + trigger + " decides in " + booking.status()
                    + " (" + decided + ")");
        }
        return BookingMachine.target(code.transition());
    }

    private static String assignments(Map<String, Object> columns, List<Object> values) {
        StringBuilder sql = new StringBuilder();
        for (Map.Entry<String, Object> column : new TreeMap<>(columns == null ? Map.<String, Object>of() : columns).entrySet()) {
            String assignment = SETTABLE.get(column.getKey());
            if (assignment == null) {
                throw new IllegalArgumentException("column not settable by a transition: " + column.getKey());
            }
            sql.append(", ").append(assignment);
            Object value = column.getValue();
            if (column.getKey().equals("refund_status") && (value == null || !REFUND_MIRROR.contains(value))) {
                throw new IllegalArgumentException("refund_status must be one of " + REFUND_MIRROR + ", not " + value);
            }
            values.add(value instanceof Instant at ? OffsetDateTime.ofInstant(at, ZoneOffset.UTC) : value);
        }
        return sql.toString();
    }
}
