package dev.seatflow.payment.store;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Advisory locks of RFC 0002 section 5.2. The booking lock is always taken first, whether or not a payment
 * row exists, then the row lock; that order is what stops a late charge after compensation.
 */
@Component
public class Locks {

    private final JdbcOperations jdbc;

    public Locks(JdbcOperations jdbc) {
        this.jdbc = jdbc;
    }

    /** Held until the caller's transaction ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void booking(UUID bookingId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('booking:' || ?, 0))::text",
                String.class, bookingId.toString());
    }
}
