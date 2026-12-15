package dev.seatflow.payment.testsupport;

import dev.seatflow.payment.app.CreatePayment;
import dev.seatflow.payment.app.PaymentCreator;
import dev.seatflow.payment.app.PaymentWorker;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A payment application wired to a {@link StubProvider}, with the 1 s tick off so a test calls
 * {@link PaymentWorker#tick()} itself. {@link #park()} ends every payment of earlier tests, so a tick only sees
 * the rows of the test that runs.
 */
public final class WorkerFixture implements AutoCloseable {

    public static final String CARD_TOKEN = "tok_0123456789abcdef";
    public static final long AMOUNT = 45000;

    public final StubProvider stub;
    public final ConfigurableApplicationContext app;
    public final JdbcTemplate jdbc;
    public final PaymentWorker worker;
    private final PaymentCreator creator;

    public WorkerFixture(String... extra) throws IOException {
        this(false, extra);
    }

    /** The same application with the real 1 s schedule running, for measuring what the scheduler does. */
    public static WorkerFixture scheduled(String... extra) throws IOException {
        return new WorkerFixture(true, extra);
    }

    private WorkerFixture(boolean schedule, String... extra) throws IOException {
        stub = StubProvider.start();
        String[] args = new String[extra.length + 4];
        args[0] = "--provider.base-url=" + stub.baseUrl();
        args[1] = "--PROVIDER_API_KEY=" + StubProvider.API_KEY;
        args[2] = "--payment.worker.schedule=" + schedule;
        args[3] = "--payment.worker.sweep-every-ticks=1";
        System.arraycopy(extra, 0, args, 4, extra.length);
        app = PaymentStack.start(args);
        jdbc = app.getBean(JdbcTemplate.class);
        worker = app.getBean(PaymentWorker.class);
        creator = app.getBean(PaymentCreator.class);
    }

    /** Ends the payments of earlier tests (test-only SQL) and clears what the stub saw. */
    public void park() {
        jdbc.update("UPDATE payment SET status = 'FAILED', next_retry_at = NULL, lease_owner = NULL, "
                + "lease_expires_at = NULL, verify_due_at = NULL");
        stub.forget();
    }

    /** A new INITIATED payment of 45000 paise, payable for ten minutes. */
    public UUID initiated() {
        return initiated(Instant.now().plusSeconds(600));
    }

    public UUID initiated(Instant payBy) {
        UUID booking = UUID.randomUUID();
        return creator.create(new CreatePayment(booking, "u-1", AMOUNT, "INR", CARD_TOKEN, payBy)).paymentId();
    }

    public UUID bookingOf(UUID paymentId) {
        return jdbc.queryForObject("SELECT booking_id FROM payment WHERE payment_id = ?", UUID.class, paymentId);
    }

    public String status(UUID paymentId) {
        return jdbc.queryForObject("SELECT status FROM payment WHERE payment_id = ?", String.class, paymentId);
    }

    public String failureCode(UUID paymentId) {
        return jdbc.queryForObject("SELECT failure_code FROM payment WHERE payment_id = ?", String.class, paymentId);
    }

    public int events(String type, UUID paymentId) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = ? AND aggregate_id = ?",
                Integer.class, type, paymentId.toString());
    }

    /** Makes the payment due now and drops any lease (the retry wait has passed). */
    public void due(UUID paymentId) {
        jdbc.update("UPDATE payment SET next_retry_at = now() - interval '1 second', lease_owner = NULL, "
                + "lease_expires_at = NULL WHERE payment_id = ?", paymentId);
    }

    public void payByPassed(UUID paymentId) {
        jdbc.update("UPDATE payment SET pay_by = now() - interval '1 second' WHERE payment_id = ?", paymentId);
    }

    /** A worker that died holding the row: its lease ran out. */
    public void deadWorker(UUID paymentId) {
        jdbc.update("UPDATE payment SET lease_owner = 'dead-worker', lease_expires_at = now() - interval '1 second' "
                + "WHERE payment_id = ?", paymentId);
    }

    @Override
    public void close() {
        app.close();
        stub.close();
    }
}
