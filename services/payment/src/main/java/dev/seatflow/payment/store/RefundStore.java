package dev.seatflow.payment.store;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Refund reads. Refund writes and the refund machine arrive with the refund flow (Task 24). */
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
}
