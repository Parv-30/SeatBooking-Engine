package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.PaymentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The payment table. Status changes only here, from a machine {@link Decision}. */
@Repository
public class PaymentStore {

    private static final String COLUMNS = "payment_id, booking_id, user_id, status, amount_paise, pay_by, "
            + "failure_code, ledger_txn_id, posted_paise, posted_currency, refund_on_settle, escalation_reason, "
            + "refunded_paise, refund_reserved_paise";

    private static final RowMapper<PaymentRow> ROW = PaymentStore::map;

    private final JdbcTemplate jdbc;

    public PaymentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static PaymentRow map(ResultSet rs, int n) throws SQLException {
        return new PaymentRow(rs.getObject("payment_id", UUID.class), rs.getObject("booking_id", UUID.class),
                rs.getString("user_id"), PaymentStatus.valueOf(rs.getString("status")), rs.getLong("amount_paise"),
                rs.getObject("pay_by", OffsetDateTime.class).toInstant(), rs.getString("failure_code"),
                rs.getObject("ledger_txn_id", UUID.class), (Long) rs.getObject("posted_paise"),
                rs.getString("posted_currency"), rs.getBoolean("refund_on_settle"), rs.getString("escalation_reason"),
                rs.getLong("refunded_paise"), rs.getLong("refund_reserved_paise"));
    }

    public Optional<PaymentRow> findByBooking(UUID bookingId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM payment WHERE booking_id = ?", ROW, bookingId)
                .stream().findFirst();
    }

    /** Reads and row-locks the booking's payment. Take the booking advisory lock first. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PaymentRow> lockByBooking(UUID bookingId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM payment WHERE booking_id = ? FOR UPDATE", ROW, bookingId)
                .stream().findFirst();
    }

    /**
     * Counts {@code paise} against the refund cap. The condition is the cap itself, so even a caller that forgot
     * the row lock cannot reserve past it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(UUID paymentId, long paise) {
        int moved = jdbc.update("UPDATE payment SET refund_reserved_paise = refund_reserved_paise + ?, "
                + "version = version + 1 WHERE payment_id = ? "
                + "AND refunded_paise + refund_reserved_paise + ? <= coalesce(posted_paise, amount_paise)",
                paise, paymentId, paise);
        if (moved != 1) {
            throw new IllegalStateException("refund cap changed under the payment lock");
        }
    }

    /** Bookings whose SETTLED payment is owed a refund that does not exist yet (refund_on_settle, no refund row). */
    public java.util.List<UUID> owedRefundBookings(int limit) {
        return jdbc.queryForList("SELECT p.booking_id FROM payment p WHERE p.status = 'SETTLED' AND p.refund_on_settle "
                + "AND NOT EXISTS (SELECT 1 FROM refund r WHERE r.booking_id = p.booking_id) "
                + "ORDER BY p.created_at LIMIT ?", UUID.class, limit);
    }

    /** The database clock: deadlines are judged on one clock, not on each replica's. */
    public java.time.Instant dbNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    /** P1: a new INITIATED payment. The card token is held only until the payment ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentRow insertInitiated(UUID bookingId, String userId, long amountPaise, java.time.Instant payBy,
                                      String cardToken, String correlationId, String traceId) {
        return jdbc.queryForObject("INSERT INTO payment (payment_id, booking_id, user_id, card_token, amount_paise, "
                + "pay_by, status, correlation_id, trace_id) VALUES (?, ?, ?, ?, ?, ?, 'INITIATED', ?, ?) "
                + "RETURNING " + COLUMNS, ROW, UUID.randomUUID(), bookingId, userId, cardToken, amountPaise,
                OffsetDateTime.ofInstant(payBy, java.time.ZoneOffset.UTC), correlationId, traceId);
    }

    /**
     * Applies the booking-closed decision of RFC 0002 5.2 to a row locked by the caller: P8 for INITIATED,
     * {@code refund_on_settle} (and an immediate worker pass for UNKNOWN) for the in-flight states. The
     * refund of a SETTLED payment (R1) is not done here.
     *
     * @return true when the payment moved to FAILED
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean applyBookingClosed(Decision decision, PaymentRow row) {
        switch (decision.action()) {
            case MOVE -> {
                if (!"P8".equals(decision.id())) {
                    throw new IllegalStateException("unexpected transition " + decision.id());
                }
                int moved = jdbc.update("UPDATE payment SET status = 'FAILED', failure_code = 'BOOKING_CLOSED', "
                        + "card_token = NULL, next_retry_at = NULL, lease_owner = NULL, lease_expires_at = NULL, "
                        + "version = version + 1 WHERE payment_id = ? AND status = 'INITIATED'", row.paymentId());
                if (moved != 1) {
                    throw new IllegalStateException("payment changed under its lock");
                }
                return true;
            }
            case FLAG -> {
                if (decision.effect() == Decision.Effect.SET_REFUND_ON_SETTLE) {
                    jdbc.update("UPDATE payment SET refund_on_settle = true, version = version + 1 "
                            + "WHERE payment_id = ? AND NOT refund_on_settle", row.paymentId());
                } else if (decision.effect() == Decision.Effect.CREATE_REFUND_R1) {
                    // A SETTLED payment whose booking is compensating: record durably that a refund is owed, so
                    // the refund sweep (Task 24) creates it even though this event is never reprocessed.
                    jdbc.update("UPDATE payment SET refund_on_settle = true, version = version + 1 "
                            + "WHERE payment_id = ? AND NOT refund_on_settle", row.paymentId());
                } else if (decision.effect() == Decision.Effect.SET_REFUND_ON_SETTLE_AND_RESOLVE) {
                    jdbc.update("UPDATE payment SET refund_on_settle = true, next_retry_at = clock_timestamp(), "
                            + "version = version + 1 WHERE payment_id = ?", row.paymentId());
                }
            }
            default -> {
                // STALE and the effects of other grid rows: nothing to write here
            }
        }
        return false;
    }
}
