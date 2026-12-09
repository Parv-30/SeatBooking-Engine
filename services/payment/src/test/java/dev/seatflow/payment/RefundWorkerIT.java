package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.RefundRig;
import dev.seatflow.payment.testsupport.StubProvider;
import dev.seatflow.payment.testsupport.Webhooks;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The refund worker against a real Postgres and the contract stub of the provider (RFC 0002 5.3, 6.7). */
class RefundWorkerIT {

    private static RefundRig r;

    @BeforeAll
    static void start() throws Exception {
        r = new RefundRig("--provider.webhook-secrets=" + Webhooks.SECRET);
    }

    @AfterAll
    static void stop() {
        r.close();
    }

    @BeforeEach
    void clean() throws Exception {
        r.park();
    }

    @Test
    void theRefundIsSentWithItsReferenceAsKeyAndSettlesOnlyByAStatusQuery() {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.statefulRefunds(false);

        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.stub.refundCreates()).hasSize(1);
        var call = r.stub.refundCreates().get(0);
        assertThat(call.path()).isEqualTo("/v1/payments/" + Webhooks.PROVIDER_PAYMENT + "/refunds");
        assertThat(call.header("Idempotency-Key")).isEqualTo("refund:" + b);
        assertThat(call.header("Authorization")).isEqualTo("Bearer " + StubProvider.API_KEY);
        assertThat(call.body()).contains("\"reference\":\"refund:" + b + "\"").contains("\"amountMinor\":33750")
                .contains("\"bookingId\":\"" + b + "\"").contains("\"correlationId\"").contains("\"traceId\"");
        assertThat(r.paymentColumn(b, "refunded_paise")).isZero();
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);

        r.stub.statefulRefunds(true);          // the provider now shows it posted
        r.due(b);
        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("SETTLED");
        var row = r.fx.refund(b);
        assertThat(row.get("reserved_paise")).isEqualTo(0L);
        assertThat(row.get("ledger_txn_id")).hasToString(Webhooks.REFUND_TXN.toString());
        assertThat(r.paymentColumn(b, "refunded_paise")).isEqualTo(33750);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isZero();
        assertThat(r.paymentEvents("RefundSettled", b)).isEqualTo(1);
        assertThat(r.paymentEvents("LedgerTransactionPosted", b)).isEqualTo(1);
        assertThat(r.jdbc.queryForObject("SELECT body->'payload'->>'transactionType' FROM outbox WHERE "
                + "body->>'type' = 'LedgerTransactionPosted' AND body->'payload'->>'bookingId' = ?", String.class,
                b.toString())).isEqualTo("REFUND");
    }

    @Test
    void aCreateAnswerOfSucceededNeverSettles() {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.refundCreate("refund-status-by-reference");     // a create answer that already says succeeded

        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.paymentColumn(b, "refunded_paise")).isZero();
        assertThat(r.paymentEvents("RefundSettled", b)).isZero();
    }

    @Test
    void aSignedWebhookSettlesOnceAndARedeliveryChangesNothing() throws Exception {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.statefulRefunds(false);
        r.worker.tick();
        UUID event = UUID.randomUUID();
        String body = Webhooks.refundSucceeded(event, b, 33750);

        assertThat(Webhooks.deliver(r.w.app, body).status()).isEqualTo(200);
        assertThat(Webhooks.deliver(r.w.app, body).status()).isEqualTo(200);

        assertThat(r.status(b)).isEqualTo("SETTLED");
        assertThat(r.paymentColumn(b, "refunded_paise")).isEqualTo(33750);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isZero();
        assertThat(r.paymentEvents("RefundSettled", b)).isEqualTo(1);
    }

    @Test
    void aWebhookWithAnotherAmountOrPaymentNeverSettles() throws Exception {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.statefulRefunds(false);
        r.worker.tick();
        UUID wrongAmount = UUID.randomUUID();
        UUID wrongPayment = UUID.randomUUID();

        assertThat(Webhooks.deliver(r.w.app, Webhooks.refundSucceeded(wrongAmount, b, 33751)).status()).isEqualTo(200);
        assertThat(Webhooks.deliver(r.w.app, Webhooks.refund(wrongPayment, "refund.succeeded", b, "succeeded", 33750,
                "INR", UUID.randomUUID(), Webhooks.REFUND_TXN, false)).status()).isEqualTo(200);

        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.paymentColumn(b, "refunded_paise")).isZero();
        assertThat(r.jdbc.queryForObject("SELECT reason FROM webhook_quarantine WHERE event_id = ?", String.class,
                wrongAmount)).isEqualTo("WRONG_AMOUNT");
        assertThat(r.jdbc.queryForObject("SELECT reason FROM webhook_quarantine WHERE event_id = ?", String.class,
                wrongPayment)).isEqualTo("MISMATCH_OTHER");
    }

    @Test
    void aProviderThatIsDownLeavesTheRefundUnknownAndCountsNoAttempt() throws Exception {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.down();

        for (int i = 0; i < 100; i++) {
            r.due(b);
            r.worker.tick();
        }

        assertThat(r.status(b)).isEqualTo("UNKNOWN");
        assertThat(r.fx.refund(b).get("answered_attempts")).isEqualTo(0);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);
    }

    @Test
    void twentyAnsweredTooManyRequestsEscalateAndKeepTheReservation() {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.raw("refund-create", 429, "{\"code\":\"RATE_LIMITED\",\"message\":\"slow down\"}");
        r.stub.refundByReference("refund-by-reference-not-found");

        for (int i = 0; i < 100 && !r.status(b).equals("FAILED_ESCALATED"); i++) {
            r.due(b);
            r.worker.tick();
        }

        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        var row = r.fx.refund(b);
        assertThat(row.get("answered_attempts")).isEqualTo(20);
        assertThat(row.get("escalation_reason")).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertThat(row.get("escalated_at")).isNotNull();
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);
        assertThat(r.paymentEvents("RefundFailedEscalated", b)).isEqualTo(1);
        assertThat(r.stub.refundCreates()).hasSize(20);
    }

    @Test
    void anEscalatedRefundIsQueriedSlowlyAndSettlesWhenTheProviderPosted() {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.refundCreate("refund-status-failed");
        r.worker.tick();
        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        assertThat(r.fx.refund(b).get("next_retry_at")).isNotNull();
        r.stub.refundByReference("refund-status-by-reference");

        r.due(b);
        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("SETTLED");
        assertThat(r.paymentColumn(b, "refunded_paise")).isEqualTo(33750);
    }

    @Test
    void aRefundUnsettledOverAnHourIsAlertedOnce() {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.jdbc.update("UPDATE refund SET created_at = now() - interval '2 hours', next_retry_at = NULL WHERE booking_id = ?", b);

        r.worker.tick();
        assertThat(r.fx.refund(b).get("slow_alerted_at")).isNotNull();
        Object first = r.fx.refund(b).get("slow_alerted_at");
        r.worker.tick();

        assertThat(r.fx.refund(b).get("slow_alerted_at")).isEqualTo(first);
    }

    @Test
    void aRefundWebhookForAnUnknownOrMalformedReferenceIsQuarantinedAndSettlesNothing() throws Exception {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.statefulRefunds(false);
        r.worker.tick();
        UUID unknown = UUID.randomUUID();
        UUID malformed = UUID.randomUUID();
        String body = Webhooks.refundSucceeded(unknown, b, 33750).replace("refund:" + b, "refund:" + UUID.randomUUID());
        String bad = Webhooks.refundSucceeded(malformed, b, 33750).replace("refund:" + b, "refund:not-a-uuid");

        assertThat(Webhooks.deliver(r.w.app, body).status()).isEqualTo(200);
        assertThat(Webhooks.deliver(r.w.app, bad).status()).isEqualTo(200);

        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.jdbc.queryForObject("SELECT reason FROM webhook_quarantine WHERE event_id = ?", String.class,
                unknown)).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(r.jdbc.queryForObject("SELECT reason FROM webhook_quarantine WHERE event_id = ?", String.class,
                malformed)).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id IN (?, ?)", Integer.class,
                unknown, malformed)).isZero();
    }

    @Test
    void aWebhookAndTheWorkerSettlingTogetherWriteOneRefundSettled() throws Exception {
        UUID b = r.booking(45000);
        r.refund(b, 75);
        r.stub.statefulRefunds(true);
        r.worker.tick();                                          // sent: PENDING
        r.due(b);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var hook = pool.submit(() -> Webhooks.deliver(r.w.app, Webhooks.refundSucceeded(UUID.randomUUID(), b, 33750)));
            var work = pool.submit(() -> r.worker.tick());
            hook.get();
            work.get();
        } finally {
            pool.shutdownNow();
        }
        r.due(b);
        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("SETTLED");
        assertThat(r.paymentEvents("RefundSettled", b)).isEqualTo(1);
        assertThat(r.paymentColumn(b, "refunded_paise")).isEqualTo(33750);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isZero();
    }
}
