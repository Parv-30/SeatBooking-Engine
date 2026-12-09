package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.WebhookFixture;
import dev.seatflow.payment.testsupport.Webhooks;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The {@code payment.attention} row of the grid (RFC 0002 5.2): P4 while pending, an escalation otherwise. */
class PaymentAttentionIT {

    private static WebhookFixture f;

    @BeforeAll
    static void start() throws Exception {
        f = new WebhookFixture();
    }

    @AfterAll
    static void stop() {
        f.close();
    }

    @BeforeEach
    void clean() throws Exception {
        f.w.park();
        f.w.stub.up();
    }

    private UUID attention(UUID payment, String status) throws Exception {
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "payment.attention", f.w.bookingOf(payment), status, 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, null, null, true);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        return event;
    }

    @Test
    void aPendingPaymentBecomesUnknownNeverFailed() throws Exception {
        UUID payment = f.pending();
        UUID event = attention(payment, "processing");
        assertThat(f.w.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.w.events("PaymentOutcomeUnknown", payment)).isEqualTo(1);
        assertThat(f.inbox(event)).isEqualTo(1);
    }

    @Test
    void anUnknownCapturedOrFailedPaymentIsEscalatedWithoutAStatusChange() throws Exception {
        UUID unknown = f.pending();
        f.w.jdbc.update("UPDATE payment SET status = 'UNKNOWN' WHERE payment_id = ?", unknown);
        UUID captured = f.captured();
        UUID failed = f.failed();
        for (UUID payment : new UUID[] {unknown, captured, failed}) {
            String before = f.w.status(payment);
            attention(payment, "failed");
            var row = f.row(payment);
            assertThat(row.get("status")).isEqualTo(before);
            assertThat(row.get("escalated_at")).isNotNull();
            assertThat(row.get("escalation_reason")).isEqualTo("PROVIDER_ATTENTION");
        }
        assertThat(f.w.status(failed)).isEqualTo("FAILED");
    }

    @Test
    void aRedeliveredAttentionChangesNothingTwice() throws Exception {
        UUID payment = f.captured();
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "payment.attention", f.w.bookingOf(payment), "failed", 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, null, null, true);
        Webhooks.deliver(f.w.app, body);
        Object first = f.row(payment).get("escalated_at");
        Webhooks.deliver(f.w.app, body);
        assertThat(f.row(payment).get("escalated_at")).isEqualTo(first);
        assertThat(f.inbox(event)).isEqualTo(1);
    }

    @Test
    void anInitiatedOrSettledPaymentCannotNeedAttention() throws Exception {
        UUID initiated = f.w.initiated();
        UUID event = attention(initiated, "processing");
        assertThat(f.w.status(initiated)).isEqualTo("INITIATED");
        assertThat(f.quarantine(event).get(0).get("reason")).isEqualTo("IMPOSSIBLE_STATE");

        UUID settled = f.pending();
        Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), f.w.bookingOf(settled), 45000));
        UUID late = attention(settled, "processing");
        assertThat(f.w.status(settled)).isEqualTo("SETTLED");
        assertThat(f.quarantine(late)).hasSize(1);
    }

    @Test
    void aMismatchedPaymentKeepsItsReason() throws Exception {
        UUID payment = f.captured();
        f.w.jdbc.update("UPDATE payment SET escalation_reason = 'MISMATCH', posted_paise = 40000, "
                + "posted_currency = 'INR' WHERE payment_id = ?", payment);
        attention(payment, "failed");
        var row = f.row(payment);
        assertThat(row.get("escalation_reason")).isEqualTo("MISMATCH");
        assertThat(row.get("escalated_at")).isNull();
    }

    @Test
    void anotherPaymentsAttentionIsNotApplied() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();
        f.w.jdbc.update("UPDATE payment SET provider_payment_id = ? WHERE payment_id = ?", UUID.randomUUID(), payment);
        String body = Webhooks.body(event, "payment.attention", f.w.bookingOf(payment), "processing", 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, null, null, true);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(f.w.status(payment)).isEqualTo("CAPTURE_PENDING");
        assertThat(f.quarantine(event).get(0).get("reason")).isEqualTo("MISMATCH_OTHER");
    }
}
