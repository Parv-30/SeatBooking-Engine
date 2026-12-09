package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.WebhookFixture;
import dev.seatflow.payment.testsupport.Webhooks;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** P9 (RFC 0002 5.2): a matched posted record arrives for a FAILED payment: money moved, so it is refunded in full. */
class LatePostingAfterFailedIT {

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

    @Test
    void p9ForcesTheFullRefundInTheSameTransaction() throws Exception {
        UUID payment = f.failed();
        UUID booking = f.w.bookingOf(payment);
        UUID event = UUID.randomUUID();

        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(event, booking, 45000)).status()).isEqualTo(200);

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("SETTLED");
        assertThat(row.get("settled_via")).isEqualTo("WEBHOOK");
        assertThat(row.get("refund_on_settle")).isEqualTo(true);
        assertThat(row.get("card_token")).isNull();
        assertThat(row.get("refund_reserved_paise")).isEqualTo(45000L);
        assertThat(f.payload("PaymentSettled", payment, "refundForced")).isEqualTo("true");
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.w.events("LedgerTransactionPosted", payment)).isEqualTo(1);
        assertThat(f.w.events("RefundCreated", payment)).isEqualTo(1);
        assertThat(f.payload("RefundCreated", payment, "amountPaise")).isEqualTo("45000");
        var refund = f.w.jdbc.queryForMap("SELECT amount_paise, status, trigger, slab_percent FROM refund "
                + "WHERE payment_id = ?", payment);
        assertThat(refund.get("amount_paise")).isEqualTo(45000L);
        assertThat(refund.get("status")).isEqualTo("REQUESTED");
        assertThat(refund.get("trigger")).isEqualTo("SYSTEM");
        assertThat(refund.get("slab_percent")).isEqualTo(100);

        // a redelivery (and a second event for the same record) adds neither a settlement nor a second refund
        Webhooks.deliver(f.w.app, Webhooks.succeeded(event, booking, 45000));
        Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking, 45000));
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.w.events("RefundCreated", payment)).isEqualTo(1);
        assertThat(f.refunds(payment)).isEqualTo(1);
    }

    @Test
    void aWrongAmountOnAFailedPaymentDoesNotSettleItAndIsVerifiedFirst() throws Exception {
        UUID payment = f.failed();
        UUID event = UUID.randomUUID();

        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(event, f.w.bookingOf(payment), 40000)).status())
                .isEqualTo(200);

        assertThat(f.w.status(payment)).isEqualTo("FAILED");
        assertThat(f.row(payment).get("verify_due_at")).isNotNull();
        assertThat(f.w.events("PaymentSettled", payment)).isZero();
        assertThat(f.refunds(payment)).isZero();
    }
}
