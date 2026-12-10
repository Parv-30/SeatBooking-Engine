package dev.seatflow.payment.testsupport;

import dev.seatflow.payment.app.MismatchVerifier;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A {@link WorkerFixture} that also receives webhooks (two secrets, as during a rotation). */
public final class WebhookFixture implements AutoCloseable {

    public final WorkerFixture w;
    public final MismatchVerifier verifier;

    public WebhookFixture(String... extra) throws IOException {
        List<String> args = new ArrayList<>(List.of("--provider.webhook-secrets=" + Webhooks.SECRET + ","
                + Webhooks.SECOND));
        args.addAll(List.of(extra));
        w = new WorkerFixture(args.toArray(new String[0]));
        verifier = w.app.getBean(MismatchVerifier.class);
    }

    /** A new payment in CAPTURE_PENDING with no lease (as after a send whose answer has not arrived). */
    public UUID pending() {
        UUID payment = w.initiated();
        w.jdbc.update("UPDATE payment SET status = 'CAPTURE_PENDING', next_retry_at = NULL WHERE payment_id = ?", payment);
        return payment;
    }

    /** A new payment CAPTURED by the create response of the contract fixture (never settled by it). */
    public UUID captured() {
        UUID payment = w.initiated();
        w.stub.create("create-succeeded");
        w.worker.tick();
        if (!"CAPTURED".equals(w.status(payment))) {
            throw new IllegalStateException("expected CAPTURED, got " + w.status(payment));
        }
        w.jdbc.update("UPDATE payment SET next_retry_at = NULL WHERE payment_id = ?", payment);
        return payment;
    }

    /** A new payment FAILED by a declined create response. */
    public UUID failed() {
        UUID payment = w.initiated();
        w.stub.create("create-failed");
        w.worker.tick();
        if (!"FAILED".equals(w.status(payment))) {
            throw new IllegalStateException("expected FAILED, got " + w.status(payment));
        }
        return payment;
    }

    public Map<String, Object> row(UUID payment) {
        return w.jdbc.queryForMap("SELECT * FROM payment WHERE payment_id = ?", payment);
    }

    public int inbox(UUID eventId) {
        return w.jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE consumer = 'payment-webhook' "
                + "AND event_id = ?", Integer.class, eventId);
    }

    public List<Map<String, Object>> quarantine(UUID eventId) {
        return w.jdbc.queryForList("SELECT * FROM webhook_quarantine WHERE event_id = ?", eventId);
    }

    public String payload(String type, UUID payment, String field) {
        return w.jdbc.queryForObject("SELECT body->'payload'->>? FROM outbox WHERE body->>'type' = ? AND aggregate_id = ? "
                + "ORDER BY aggregate_seq LIMIT 1", String.class, field, type, payment.toString());
    }

    public int refunds(UUID payment) {
        return w.jdbc.queryForObject("SELECT count(*) FROM refund WHERE payment_id = ?", Integer.class, payment);
    }

    /** Runs DDL as the database superuser (test-only: a trigger that makes the next write fail). */
    public void ddl(String sql) throws Exception {
        String url = "jdbc:postgresql://" + PaymentStack.POSTGRES.getHost() + ":" + PaymentStack.POSTGRES.getMappedPort(5432)
                + "/" + PaymentStack.POSTGRES.getDatabaseName();
        try (Connection c = DriverManager.getConnection(url, PaymentStack.POSTGRES.getUsername(),
                PaymentStack.POSTGRES.getPassword()); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    @Override
    public void close() {
        w.close();
    }
}
