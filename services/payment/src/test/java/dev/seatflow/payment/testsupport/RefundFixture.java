package dev.seatflow.payment.testsupport;

import dev.seatflow.payment.app.CreatePayment;
import dev.seatflow.payment.app.PaymentCreator;
import dev.seatflow.payment.app.RefundCommand;
import dev.seatflow.payment.app.RefundCreator;
import dev.seatflow.payment.app.RefundOutcome;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentStore;
import java.time.Instant;
import java.util.UUID;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Test setup for refund tests: payments in a chosen state, and the refund creator run under the payment lock. */
public final class RefundFixture {

    public final JdbcTemplate jdbc;
    private final PaymentCreator creator;
    private final RefundCreator refunds;
    private final PaymentStore payments;
    private final Locks locks;
    private final TransactionTemplate tx;

    public RefundFixture(ConfigurableApplicationContext app) {
        jdbc = app.getBean(JdbcTemplate.class);
        creator = app.getBean(PaymentCreator.class);
        refunds = app.getBean(RefundCreator.class);
        payments = app.getBean(PaymentStore.class);
        locks = app.getBean(Locks.class);
        tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
    }

    /** A payment of {@code amount} paise in state {@code status}. */
    public UUID payment(long amount, String status) {
        UUID booking = UUID.randomUUID();
        creator.create(new CreatePayment(booking, "u", amount, "INR", "tok", Instant.now().plusSeconds(600)));
        jdbc.update("UPDATE payment SET status = ? WHERE booking_id = ?", status, booking);
        return booking;
    }

    public UUID settled(long amount) {
        return payment(amount, "SETTLED");
    }

    /** What a caller does: advisory lock, row lock, create. */
    public RefundOutcome create(UUID booking, RefundCommand cmd) {
        return tx.execute(s -> {
            locks.booking(booking);
            return refunds.create(payments.lockByBooking(booking).orElseThrow(), cmd);
        });
    }

    /** The same without the advisory lock: the row lock alone must serialise. */
    public RefundOutcome createRowLockOnly(UUID booking, RefundCommand cmd) {
        return tx.execute(s -> refunds.create(payments.lockByBooking(booking).orElseThrow(), cmd));
    }

    public int events(UUID booking, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = ? "
                + "AND body->'payload'->>'bookingId' = ?", Integer.class, type, booking.toString());
    }

    public java.util.Map<String, Object> refund(UUID booking) {
        return jdbc.queryForMap("SELECT * FROM refund WHERE booking_id = ?", booking);
    }

    public long reserved(UUID booking) {
        return jdbc.queryForObject("SELECT refund_reserved_paise FROM payment WHERE booking_id = ?", Long.class,
                booking);
    }
}
