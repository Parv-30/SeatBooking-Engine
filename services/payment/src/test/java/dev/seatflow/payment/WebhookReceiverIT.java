package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.CreatePayment;
import dev.seatflow.payment.app.PaymentCreator;
import dev.seatflow.payment.testsupport.WebhookFixture;
import dev.seatflow.payment.testsupport.WorkerFixture;
import dev.seatflow.payment.testsupport.Webhooks;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The signed webhook receiver against a real Postgres (RFC 0002 9.7, W1 to W5, X9). */
class WebhookReceiverIT {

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

    private UUID booking(UUID payment) {
        return f.w.bookingOf(payment);
    }

    // ---- authentication -----------------------------------------------------------------------------------

    @Test
    void aBadMissingOrStaleSignatureIs401AndNothingIsWritten() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();
        byte[] body = Webhooks.succeeded(event, booking(payment), 45000).getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();

        assertThat(Webhooks.post(f.w.app, body, null).status()).isEqualTo(401);
        assertThat(Webhooks.post(f.w.app, body, Webhooks.sign("whsec_wrong", now, body)).status()).isEqualTo(401);
        assertThat(Webhooks.post(f.w.app, body, Webhooks.sign(Webhooks.SECRET, now - 301, body)).status()).isEqualTo(401);
        // well past the window: the server's clock moves on, so +301 can read as 300. The exact edge is WebhookSignatureTest's.
        assertThat(Webhooks.post(f.w.app, body, Webhooks.sign(Webhooks.SECRET, now + 360, body)).status()).isEqualTo(401);
        byte[] tampered = body.clone();
        tampered[20] ^= 1;
        assertThat(Webhooks.post(f.w.app, tampered, Webhooks.sign(Webhooks.SECRET, now, body)).status()).isEqualTo(401);

        assertThat(f.w.status(payment)).isEqualTo("CAPTURE_PENDING");
        assertThat(f.inbox(event)).isZero();
        assertThat(f.quarantine(event)).isEmpty();
    }

    @Test
    void eitherRotationSecretIsAcceptedAndTheEndpointNeedsNoJwt() throws Exception {
        UUID payment = f.pending();
        byte[] body = Webhooks.succeeded(UUID.randomUUID(), booking(payment), 45000).getBytes(StandardCharsets.UTF_8);
        assertThat(Webhooks.post(f.w.app, body, Webhooks.sign(Webhooks.SECOND, Instant.now().getEpochSecond(), body))
                .status()).isEqualTo(200);
        assertThat(f.w.status(payment)).isEqualTo("SETTLED");
    }

    @Test
    void aBodyAbove16KbIs413() throws Exception {
        byte[] body = ("{\"pad\":\"" + "x".repeat(17 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
        assertThat(Webhooks.post(f.w.app, body, Webhooks.sign(Webhooks.SECRET, Instant.now().getEpochSecond(), body))
                .status()).isEqualTo(413);
    }

    // ---- settlement ---------------------------------------------------------------------------------------

    @Test
    void aMatchedWebhookSettlesACapturePendingPaymentWithTheThreeEvents() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();

        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(event, booking(payment), 45000)).status()).isEqualTo(200);

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("SETTLED");
        assertThat(row.get("settled_via")).isEqualTo("WEBHOOK");
        assertThat(row.get("ledger_txn_id")).hasToString(Webhooks.LEDGER_TXN.toString());
        assertThat(row.get("provider_payment_id")).hasToString(Webhooks.PROVIDER_PAYMENT.toString());
        assertThat(row.get("card_token")).isNull();
        assertThat(f.w.events("PaymentCaptured", payment)).isEqualTo(1);
        assertThat(f.w.events("LedgerTransactionPosted", payment)).isEqualTo(1);
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.payload("LedgerTransactionPosted", payment, "via")).isEqualTo("WEBHOOK");
        assertThat(f.payload("PaymentSettled", payment, "refundForced")).isEqualTo("false");
        assertThat(f.refunds(payment)).isZero();
        assertThat(f.inbox(event)).isEqualTo(1);
        assertThat(f.quarantine(event)).isEmpty();
    }

    @Test
    void aMatchedWebhookSettlesACapturedAndAnUnknownPayment() throws Exception {
        UUID captured = f.captured();
        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking(captured), 45000)).status())
                .isEqualTo(200);
        assertThat(f.w.status(captured)).isEqualTo("SETTLED");
        assertThat(f.w.events("PaymentCaptured", captured)).isEqualTo(1);          // from the create response only
        assertThat(f.w.events("PaymentSettled", captured)).isEqualTo(1);

        UUID unknown = f.pending();
        f.w.jdbc.update("UPDATE payment SET status = 'UNKNOWN' WHERE payment_id = ?", unknown);
        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking(unknown), 45000)).status())
                .isEqualTo(200);
        assertThat(f.w.status(unknown)).isEqualTo("SETTLED");
    }

    @Test
    void duplicate() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();
        String body = Webhooks.succeeded(event, booking(payment), 45000);

        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);         // fresh signature, same event id
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);

        assertThat(f.w.status(payment)).isEqualTo("SETTLED");
        assertThat(f.inbox(event)).isEqualTo(1);
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.w.events("LedgerTransactionPosted", payment)).isEqualTo(1);
    }

    @Test
    void aDifferentEventForAnAlreadySettledPaymentChangesNothing() throws Exception {
        UUID payment = f.pending();
        Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking(payment), 45000));
        UUID again = UUID.randomUUID();

        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(again, booking(payment), 45000)).status()).isEqualTo(200);

        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.inbox(again)).isEqualTo(1);                                    // consumed as a no-op
        assertThat(f.refunds(payment)).isZero();
    }

    @Test
    void beforeResponse() throws Exception {
        UUID payment = f.w.initiated();
        UUID booking = booking(payment);
        f.w.stub.create("create-succeeded");
        // the webhook overtakes the create response: it arrives while the payment is CAPTURE_PENDING
        f.w.stub.onCreate(() -> {
            try {
                assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking, 45000)).status())
                        .isEqualTo(200);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        f.w.worker.tick();
        f.w.stub.onCreate(null);

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("SETTLED");
        assertThat(row.get("settled_via")).isEqualTo("WEBHOOK");
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.w.events("PaymentCaptured", payment)).isEqualTo(1);             // the late create response added none
        assertThat(f.w.events("LedgerTransactionPosted", payment)).isEqualTo(1);
    }

    @Test
    void afterQuery() throws Exception {
        UUID payment = f.captured();
        f.w.stub.byReference("status-by-reference");
        f.w.jdbc.update("UPDATE payment SET captured_at = now() - interval '6 seconds', "
                + "next_retry_at = now() - interval '1 second' WHERE payment_id = ?", payment);
        f.w.worker.tick();
        assertThat(f.w.status(payment)).isEqualTo("SETTLED");
        UUID event = UUID.randomUUID();

        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(event, booking(payment), 45000)).status()).isEqualTo(200);

        assertThat(f.row(payment).get("settled_via")).isEqualTo("STATUS_QUERY");
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.w.events("LedgerTransactionPosted", payment)).isEqualTo(1);
        assertThat(f.inbox(event)).isEqualTo(1);
    }

    @Test
    void crashBeforeCommit() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();
        String body = Webhooks.succeeded(event, booking(payment), 45000);
        f.ddl("CREATE OR REPLACE FUNCTION payment.it_fail_settled() RETURNS trigger AS $$ BEGIN "
                + "RAISE EXCEPTION 'it: crash before commit'; END $$ LANGUAGE plpgsql");
        f.ddl("CREATE TRIGGER it_fail_settled BEFORE INSERT ON payment.outbox FOR EACH ROW "
                + "WHEN (NEW.body->>'type' = 'PaymentSettled') EXECUTE FUNCTION payment.it_fail_settled()");
        try {
            int status = Webhooks.deliver(f.w.app, body).status();
            assertThat(status).isGreaterThanOrEqualTo(500);                       // never a 2xx: the provider redelivers
            assertThat(f.w.status(payment)).isEqualTo("CAPTURE_PENDING");        // nothing half applied
            assertThat(f.inbox(event)).isZero();
            assertThat(f.w.events("PaymentCaptured", payment)).isZero();
        } finally {
            f.ddl("DROP TRIGGER it_fail_settled ON payment.outbox");
        }

        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);      // the redelivery applies it once
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(f.w.status(payment)).isEqualTo("SETTLED");
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.inbox(event)).isEqualTo(1);
    }

    // ---- authentic but not applicable ----------------------------------------------------------------------

    @Test
    void mismatch() throws Exception {
        UUID payment = f.pending();
        UUID wrongAmount = UUID.randomUUID();
        UUID wrongTxn = UUID.randomUUID();
        f.w.jdbc.update("UPDATE payment SET ledger_txn_id = ?, provider_payment_id = ? WHERE payment_id = ?",
                Webhooks.LEDGER_TXN, Webhooks.PROVIDER_PAYMENT, payment);

        // another amount of our record: quarantined, verification scheduled, never settled, no inbox row
        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(wrongAmount, booking(payment), 40000)).status())
                .isEqualTo(200);
        assertThat(f.w.status(payment)).isEqualTo("CAPTURE_PENDING");
        assertThat(f.inbox(wrongAmount)).isZero();
        assertThat(f.quarantine(wrongAmount)).hasSize(1);
        assertThat(f.quarantine(wrongAmount).get(0).get("reason")).isEqualTo("WRONG_AMOUNT");
        assertThat(f.row(payment).get("verify_due_at")).isNotNull();
        assertThat(f.w.events("PaymentSettled", payment)).isZero();

        // another ledger transaction: not this payment's record, quarantined for manual action
        String other = Webhooks.body(wrongTxn, "payment.succeeded", booking(payment), "succeeded", 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, UUID.randomUUID(), null, false);
        assertThat(Webhooks.deliver(f.w.app, other).status()).isEqualTo(200);
        assertThat(f.inbox(wrongTxn)).isZero();
        assertThat(f.quarantine(wrongTxn).get(0).get("reason")).isEqualTo("MISMATCH_OTHER");
        assertThat(f.w.status(payment)).isEqualTo("CAPTURE_PENDING");

        // a redelivery of the same bad notification does not pile up rows
        Webhooks.deliver(f.w.app, Webhooks.succeeded(wrongAmount, booking(payment), 40000));
        assertThat(f.quarantine(wrongAmount)).hasSize(1);
    }

    @Test
    void anotherCurrencyIsAWrongAmountToo() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "payment.succeeded", booking(payment), "succeeded", 45000, "USD",
                Webhooks.PROVIDER_PAYMENT, Webhooks.LEDGER_TXN, null, false);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(f.w.status(payment)).isEqualTo("CAPTURE_PENDING");
        assertThat(f.quarantine(event).get(0).get("reason")).isEqualTo("WRONG_AMOUNT");
    }

    @Test
    void redeliverAfterFix() throws Exception {
        UUID event = UUID.randomUUID();
        UUID booking = UUID.randomUUID();
        String body = Webhooks.succeeded(event, booking, 45000);

        // the payment is not known yet: quarantined, no inbox row, and the answer is the usual 200
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(f.quarantine(event).get(0).get("reason")).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(f.inbox(event)).isZero();

        // the fix: the payment exists now; the provider's manual redelivery (same body, same event id) applies
        UUID payment = f.w.app.getBean(PaymentCreator.class).create(new CreatePayment(booking, "u-1", 45000, "INR",
                WorkerFixture.CARD_TOKEN, Instant.now().plusSeconds(600))).paymentId();
        f.w.jdbc.update("UPDATE payment SET status = 'CAPTURE_PENDING', next_retry_at = NULL WHERE payment_id = ?", payment);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);

        assertThat(f.w.status(payment)).isEqualTo("SETTLED");
        assertThat(f.inbox(event)).isEqualTo(1);
    }

    @Test
    void anUnknownReferenceAnswersExactlyLikeAKnownOne() throws Exception {
        UUID payment = f.pending();
        var known = Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking(payment), 45000));
        var unknown = Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), UUID.randomUUID(), 45000));
        var notEvenAUuid = Webhooks.deliver(f.w.app, Webhooks.body(UUID.randomUUID(), "payment.succeeded", UUID.randomUUID(),
                "succeeded", 1, "INR", Webhooks.PROVIDER_PAYMENT, Webhooks.LEDGER_TXN, null, false)
                .replaceAll("\"reference\":\"[^\"]+\"", "\"reference\":\"topup-77\""));
        assertThat(unknown).isEqualTo(known);
        assertThat(notEvenAUuid).isEqualTo(known);
    }

    @Test
    void aMalformedButAuthenticBodyIsQuarantinedNotRetriedForever() throws Exception {
        assertThat(Webhooks.deliver(f.w.app, "not json at all").status()).isEqualTo(200);
        assertThat(Webhooks.deliver(f.w.app, "{\"id\":\"" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\","
                + "\"data\":{\"reference\":\"x\"}}").status()).isEqualTo(200);
        assertThat(f.w.jdbc.queryForObject("SELECT count(*) FROM webhook_quarantine WHERE reason = 'MALFORMED'",
                Integer.class)).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aRefundWebhookWithoutARefundReferenceIsQuarantinedAndTouchesNothing() throws Exception {
        UUID payment = f.captured();
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "refund.succeeded", booking(payment), "succeeded", 100, "INR",
                Webhooks.PROVIDER_PAYMENT, Webhooks.LEDGER_TXN, null, false);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        // the refund path exists now: a reference that is not "refund:{booking}" is simply unknown
        assertThat(f.quarantine(event).get(0).get("reason")).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(f.inbox(event)).isZero();
        assertThat(f.w.status(payment)).isEqualTo("CAPTURED");
    }

    // ---- failed -------------------------------------------------------------------------------------------

    @Test
    void aFailedWebhookFailsAPendingPaymentOnce() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "payment.failed", booking(payment), "failed", 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, null, "INSUFFICIENT_FUNDS", false);

        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);

        assertThat(f.w.status(payment)).isEqualTo("FAILED");
        assertThat(f.w.failureCode(payment)).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(f.w.events("PaymentFailed", payment)).isEqualTo(1);
        assertThat(f.row(payment).get("card_token")).isNull();
    }

    @Test
    void aFailedWebhookNeverUndoesMoneyThatMoved() throws Exception {
        UUID captured = f.captured();
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "payment.failed", booking(captured), "failed", 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, null, "DECLINED", false);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(f.w.status(captured)).isEqualTo("CAPTURED");                    // re-read: it is not the row it assumed
        assertThat(f.quarantine(event).get(0).get("reason")).isEqualTo("IMPOSSIBLE_STATE");
        assertThat(f.inbox(event)).isZero();

        UUID settled = f.pending();
        Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking(settled), 45000));
        UUID late = UUID.randomUUID();
        Webhooks.deliver(f.w.app, Webhooks.body(late, "payment.failed", booking(settled), "failed", 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, null, "DECLINED", false));
        assertThat(f.w.status(settled)).isEqualTo("SETTLED");
        assertThat(f.quarantine(late)).hasSize(1);
    }

    @Test
    void aFailedWebhookThatContradictsItsOwnStatusIsNotTrusted() throws Exception {
        UUID payment = f.pending();
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "payment.failed", booking(payment), "succeeded", 45000, "INR",
                Webhooks.PROVIDER_PAYMENT, Webhooks.LEDGER_TXN, null, false);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(f.w.status(payment)).isEqualTo("CAPTURE_PENDING");
        assertThat(f.quarantine(event).get(0).get("reason")).isEqualTo("BAD_BODY");
    }
}
