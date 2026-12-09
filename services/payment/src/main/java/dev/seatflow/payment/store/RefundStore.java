package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.RefundMachine;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The refund table. A refund is created here from a creation {@link Decision} (R1 or R8); later transitions arrive with the worker. */
@Repository
public class RefundStore {

    private final JdbcTemplate jdbc;

    public RefundStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<RefundRow> findByBooking(UUID bookingId) {
        return jdbc.query("SELECT refund_id, status, amount_paise FROM refund WHERE booking_id = ?",
                (rs, n) -> new RefundRow(rs.getObject("refund_id", UUID.class), rs.getString("status"),
                        rs.getLong("amount_paise")), bookingId).stream().findFirst();
    }

    /** Inserts the refund in the state the creation decision targets. {@code requested} is audit only. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void insert(Decision decision, UUID refundId, UUID paymentId, UUID bookingId, long amountPaise,
                       Long requestedPaise, long reservedPaise, long feePaise, Integer slabPercent, String trigger,
                       String escalationReason) {
        if (decision.action() != Decision.Action.MOVE) {
            throw new IllegalArgumentException("a refund is created by R1 or R8");
        }
        String state = RefundMachine.target(decision.id()).name();
        jdbc.update("INSERT INTO refund (refund_id, payment_id, booking_id, reference, amount_paise, requested_paise, "
                + "reserved_paise, fee_paise, slab_percent, trigger, status, escalation_reason, escalated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ?::text IS NULL THEN NULL ELSE now() END)",
                refundId, paymentId, bookingId, "refund:" + bookingId, amountPaise, requestedPaise, reservedPaise,
                feePaise, slabPercent, trigger, state, escalationReason, escalationReason);
    }
}
