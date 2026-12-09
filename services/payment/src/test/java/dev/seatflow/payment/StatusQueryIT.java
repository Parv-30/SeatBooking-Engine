package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.WorkerFixture;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** X8: the posted record is found by the authenticated status query when no webhook arrives (RFC 0002 6.5). */
class StatusQueryIT {

    private static WorkerFixture f;

    @BeforeAll
    static void start() throws IOException {
        f = new WorkerFixture();
    }

    @AfterAll
    static void stop() {
        f.close();
    }

    @BeforeEach
    void clean() throws IOException {
        f.park();
        f.stub.up();
    }

    @Test
    void settlesWithoutWebhook() {
        int inboxBefore = f.jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE consumer = "
                + "'payment-webhook'", Integer.class);
        UUID payment = f.initiated();
        f.stub.create("create-succeeded");
        f.stub.byReference("status-by-reference");
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("CAPTURED");                 // the create response never settles
        f.jdbc.update("UPDATE payment SET captured_at = now() - interval '6 seconds', "
                + "next_retry_at = now() - interval '1 second' WHERE payment_id = ?", payment);

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("SETTLED");
        assertThat(f.jdbc.queryForObject("SELECT settled_via FROM payment WHERE payment_id = ?", String.class, payment))
                .isEqualTo("STATUS_QUERY");
        assertThat(f.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.events("LedgerTransactionPosted", payment)).isEqualTo(1);
        assertThat(f.jdbc.queryForObject("SELECT body->'payload'->>'via' FROM outbox WHERE body->>'type' = "
                + "'LedgerTransactionPosted' AND aggregate_id = ?", String.class, payment.toString()))
                .isEqualTo("STATUS_QUERY");
        assertThat(f.jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE consumer = 'payment-webhook'",
                Integer.class)).isEqualTo(inboxBefore);                     // no webhook was involved
    }

    @Test
    void anUnreachableProviderNeverSettlesAndTheQueryIsRetried() throws IOException {
        UUID payment = f.initiated();
        f.stub.create("create-succeeded");
        f.worker.tick();
        f.jdbc.update("UPDATE payment SET captured_at = now() - interval '6 seconds', "
                + "next_retry_at = now() - interval '1 second' WHERE payment_id = ?", payment);
        f.stub.down();

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.events("PaymentSettled", payment)).isZero();
    }
}
