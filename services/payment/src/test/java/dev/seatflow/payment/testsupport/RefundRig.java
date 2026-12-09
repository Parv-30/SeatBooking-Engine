package dev.seatflow.payment.testsupport;

import dev.seatflow.payment.app.EventContext;
import dev.seatflow.payment.app.RefundCommand;
import dev.seatflow.payment.app.RefundCommand.Basis;
import dev.seatflow.payment.app.RefundWorker;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** A payment application with a stub provider, a refund worker driven by hand, and settled payments to refund. */
public final class RefundRig implements AutoCloseable {

    public final WorkerFixture w;
    public final RefundFixture fx;
    public final StubProvider stub;
    public final JdbcTemplate jdbc;
    public final RefundWorker worker;

    public RefundRig(String... extra) throws IOException {
        w = new WorkerFixture(extra);
        fx = new RefundFixture(w.app);
        stub = w.stub;
        jdbc = w.jdbc;
        worker = w.app.getBean(RefundWorker.class);
    }

    /** Puts earlier tests' refunds out of the worker's reach and clears what the stub saw. */
    public void park() throws IOException {
        w.park();
        jdbc.update("UPDATE refund SET next_retry_at = NULL, lease_owner = NULL, lease_expires_at = NULL");
        stub.up();
        stub.delay(0);
        w.app.getBean(io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.class).circuitBreaker("provider").reset();
    }

    /** A SETTLED payment of {@code amount} paise whose provider id is the one of the contract fixtures. */
    public UUID booking(long amount) {
        UUID booking = fx.settled(amount);
        jdbc.update("UPDATE payment SET provider_payment_id = ?, ledger_txn_id = ? WHERE booking_id = ?",
                Webhooks.PROVIDER_PAYMENT, Webhooks.LEDGER_TXN, booking);
        return booking;
    }

    /** A REQUESTED refund at {@code percent} of the payment (the requested amount is the right one). */
    public UUID refund(UUID booking, int percent) {
        long amount = jdbc.queryForObject("SELECT amount_paise FROM payment WHERE booking_id = ?", Long.class, booking);
        fx.create(booking, new RefundCommand(booking, Basis.POLICY, amount * percent / 100, percent, "CUSTOMER",
                EventContext.NONE));
        return refundId(booking);
    }

    public UUID refundId(UUID booking) {
        return jdbc.queryForObject("SELECT refund_id FROM refund WHERE booking_id = ?", UUID.class, booking);
    }

    public void due(UUID booking) {
        jdbc.update("UPDATE refund SET next_retry_at = now() - interval '1 second', lease_owner = NULL, "
                + "lease_expires_at = NULL WHERE booking_id = ?", booking);
    }

    /** A worker that died holding the row: its lease ran out. */
    public void deadWorker(UUID booking) {
        jdbc.update("UPDATE refund SET lease_owner = 'dead-worker', lease_expires_at = now() - interval '1 second', "
                + "next_retry_at = now() - interval '1 second' WHERE booking_id = ?", booking);
    }

    public String status(UUID booking) {
        return jdbc.queryForObject("SELECT status FROM refund WHERE booking_id = ?", String.class, booking);
    }

    public Map<String, Object> refund(UUID booking, boolean row) {
        return fx.refund(booking);
    }

    public long paymentColumn(UUID booking, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM payment WHERE booking_id = ?", Long.class, booking);
    }

    public int paymentEvents(String type, UUID booking) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = ? "
                + "AND body->'payload'->>'bookingId' = ?", Integer.class, type, booking.toString());
    }

    @Override
    public void close() {
        w.close();
    }
}
