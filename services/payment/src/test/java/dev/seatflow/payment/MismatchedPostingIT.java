package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.StubProvider;
import dev.seatflow.payment.testsupport.WebhookFixture;
import dev.seatflow.payment.testsupport.Webhooks;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** D15, P10 and F44/F45 (RFC 0002 5.2): a wrong amount or currency is never matched; the query decides. */
class MismatchedPostingIT {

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

    /** What the provider's status query answers: the posted record of the test's choosing. */
    private static void provider(long amount, String currency) {
        f.w.stub.raw("by-reference", 200, "{\"paymentId\":\"" + Webhooks.PROVIDER_PAYMENT + "\",\"reference\":\""
                + StubProvider.EXAMPLE_REFERENCE + "\",\"status\":\"succeeded\",\"amountMinor\":" + amount
                + ",\"currency\":\"" + currency + "\",\"ledgerTransactionId\":\"" + Webhooks.LEDGER_TXN
                + "\",\"attention\":false}");
    }

    private UUID wrongAmountWebhook(UUID payment, long amount, String currency) throws Exception {
        UUID event = UUID.randomUUID();
        String body = Webhooks.body(event, "payment.succeeded", f.w.bookingOf(payment), "succeeded", amount, currency,
                Webhooks.PROVIDER_PAYMENT, Webhooks.LEDGER_TXN, null, false);
        assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
        assertThat(f.row(payment).get("verify_due_at")).as("verification scheduled").isNotNull();
        return event;
    }

    @ParameterizedTest
    @ValueSource(longs = {40000, 50000})
    void refundsExactlyPosted(long posted) throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, posted, "INR");
        provider(posted, "INR");

        f.verifier.sweep(10);

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("CAPTURED");
        assertThat(row.get("escalation_reason")).isEqualTo("MISMATCH");
        assertThat(row.get("posted_paise")).isEqualTo(posted);
        assertThat(row.get("posted_currency")).isEqualTo("INR");
        assertThat(row.get("card_token")).isNull();
        assertThat(row.get("verify_due_at")).isNull();
        assertThat(row.get("refund_reserved_paise")).isEqualTo(posted);
        assertThat((Long) row.get("refunded_paise") + (Long) row.get("refund_reserved_paise")).isLessThanOrEqualTo(posted);
        assertThat(f.refunds(payment)).isEqualTo(1);
        var refund = f.w.jdbc.queryForMap("SELECT amount_paise, reserved_paise, status, trigger FROM refund "
                + "WHERE payment_id = ?", payment);
        assertThat(refund.get("amount_paise")).isEqualTo(posted);               // exactly what was posted
        assertThat(refund.get("reserved_paise")).isEqualTo(posted);
        assertThat(refund.get("status")).isEqualTo("REQUESTED");
        assertThat(f.w.events("RefundCreated", payment)).isEqualTo(1);
        assertThat(f.w.events("PaymentMismatched", payment)).isEqualTo(1);
        assertThat(f.payload("PaymentMismatched", payment, "expectedPaise")).isEqualTo("45000");
        assertThat(f.payload("PaymentMismatched", payment, "postedPaise")).isEqualTo(String.valueOf(posted));
        assertThat(f.payload("PaymentMismatched", payment, "postedCurrency")).isEqualTo("INR");
        assertThat(f.payload("PaymentMismatched", payment, "ledgerTransactionId"))
                .isEqualTo(Webhooks.LEDGER_TXN.toString());

        f.verifier.sweep(10);                                                    // nothing left to verify: no second refund
        assertThat(f.refunds(payment)).isEqualTo(1);
        assertThat(f.w.events("PaymentMismatched", payment)).isEqualTo(1);
    }

    @Test
    void neverConfirms() throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "INR");
        provider(40000, "INR");
        f.verifier.sweep(10);

        assertThat(f.w.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.w.events("PaymentSettled", payment)).isZero();
        assertThat(f.w.events("LedgerTransactionPosted", payment)).isZero();
        assertThat(f.row(payment).get("card_token")).isNull();

        // every later payment trigger is ignored: not the right record, not the worker's query, not a failure
        UUID late = UUID.randomUUID();
        assertThat(Webhooks.deliver(f.w.app, Webhooks.succeeded(late, f.w.bookingOf(payment), 45000)).status())
                .isEqualTo(200);
        assertThat(Webhooks.deliver(f.w.app, Webhooks.body(UUID.randomUUID(), "payment.failed", f.w.bookingOf(payment),
                "failed", 45000, "INR", Webhooks.PROVIDER_PAYMENT, null, "DECLINED", false)).status()).isEqualTo(200);
        f.w.jdbc.update("UPDATE payment SET next_retry_at = now() - interval '1 second', "
                + "captured_at = now() - interval '1 minute' WHERE payment_id = ?", payment);
        f.w.stub.byReference("status-by-reference");
        f.w.worker.tick();

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("CAPTURED");
        assertThat(row.get("escalation_reason")).isEqualTo("MISMATCH");
        assertThat(f.w.events("PaymentSettled", payment)).isZero();
        assertThat(f.refunds(payment)).isEqualTo(1);
    }

    @Test
    void queryDecides() throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "INR");

        // unreachable: retried later, nothing refunded, nothing settled
        f.w.stub.down();
        f.verifier.sweep(10);
        assertThat(f.w.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.refunds(payment)).isZero();
        assertThat(f.row(payment).get("verify_due_at")).isNotNull();
        assertThat(f.row(payment).get("escalation_reason")).isNull();

        // the provider answers with the record that matches: it settles, the bad webhook was only a warning
        f.w.stub.up();
        provider(45000, "INR");
        f.w.jdbc.update("UPDATE payment SET verify_due_at = now() - interval '1 second' WHERE payment_id = ?", payment);
        f.verifier.sweep(10);

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("SETTLED");
        assertThat(row.get("settled_via")).isEqualTo("STATUS_QUERY");
        assertThat(row.get("verify_due_at")).isNull();
        assertThat(row.get("escalation_reason")).isNull();
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.w.events("PaymentMismatched", payment)).isZero();
        assertThat(f.refunds(payment)).isZero();
    }

    @Test
    void anInconclusiveQueryIsNeverAMismatch() throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "INR");
        f.w.stub.raw("by-reference", 404, "{\"code\":\"NOT_FOUND\",\"message\":\"none\"}");

        f.verifier.sweep(10);

        assertThat(f.w.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.row(payment).get("escalation_reason")).isNull();
        assertThat(f.row(payment).get("verify_due_at")).isNotNull();
        assertThat(f.refunds(payment)).isZero();
        assertThat(f.w.events("PaymentMismatched", payment)).isZero();
    }

    @Test
    void aPostedCurrencyTheProviderCannotRefundIsEscalatedForManualAction() throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "USD");
        provider(40000, "USD");

        f.verifier.sweep(10);

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("CAPTURED");
        assertThat(row.get("escalation_reason")).isEqualTo("MISMATCH");
        assertThat(row.get("posted_currency")).isEqualTo("USD");
        var refund = f.w.jdbc.queryForMap("SELECT status, escalation_reason, reserved_paise, amount_paise FROM refund "
                + "WHERE payment_id = ?", payment);
        assertThat(refund.get("status")).isEqualTo("FAILED_ESCALATED");
        assertThat(refund.get("escalation_reason")).isEqualTo("REJECTED_CURRENCY");
        assertThat(refund.get("reserved_paise")).isEqualTo(0L);
        assertThat(refund.get("amount_paise")).isEqualTo(40000L);
        assertThat(row.get("escalated_at")).isNotNull();
        assertThat(f.w.events("RefundFailedEscalated", payment)).isEqualTo(1);
        assertThat(f.w.events("PaymentMismatched", payment)).isEqualTo(1);
    }

    @Test
    void aFailedPaymentWithAConfirmedWrongPostingIsAlsoMismatched() throws Exception {
        UUID payment = f.failed();
        wrongAmountWebhook(payment, 40000, "INR");
        provider(40000, "INR");

        f.verifier.sweep(10);

        var row = f.row(payment);
        assertThat(row.get("status")).isEqualTo("CAPTURED");                    // P10: FAILED -> CAPTURED
        assertThat(row.get("escalation_reason")).isEqualTo("MISMATCH");
        assertThat(row.get("failure_code")).isNull();
        assertThat(f.refunds(payment)).isEqualTo(1);
    }

    @Test
    void anotherPaymentsRecordIsLeftForManualActionWithoutARefund() throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "INR");
        f.w.stub.raw("by-reference", 200, "{\"paymentId\":\"" + UUID.randomUUID() + "\",\"reference\":\""
                + StubProvider.EXAMPLE_REFERENCE + "\",\"status\":\"succeeded\",\"amountMinor\":40000,"
                + "\"currency\":\"INR\",\"ledgerTransactionId\":\"" + UUID.randomUUID() + "\",\"attention\":false}");
        f.w.jdbc.update("UPDATE payment SET provider_payment_id = ? WHERE payment_id = ?", Webhooks.PROVIDER_PAYMENT,
                payment);

        f.verifier.sweep(10);

        // money moved for another record: durable and listable, no refund, no status change
        var row = f.row(payment);
        assertThat(row.get("escalation_reason")).isEqualTo("MISMATCH_OTHER");
        assertThat(row.get("escalated_at")).isNotNull();
        assertThat(row.get("verify_due_at")).isNull();
        assertThat(f.refunds(payment)).isZero();
        assertThat(f.w.status(payment)).isEqualTo("CAPTURED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0|INR", "40000|usd", "40000|"})
    void aPostingThatCannotBeRefundedIsEscalatedDurably(String posted) throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "INR");
        String[] parts = posted.split("\\|", -1);
        provider(Long.parseLong(parts[0]), parts[1]);

        f.verifier.sweep(10);

        var row = f.row(payment);
        assertThat(row.get("escalation_reason")).isEqualTo("MISMATCH_UNREFUNDABLE");
        assertThat(row.get("escalated_at")).isNotNull();
        assertThat(row.get("verify_due_at")).isNull();
        assertThat(row.get("status")).isEqualTo("CAPTURED");
        assertThat(f.refunds(payment)).isZero();
        assertThat(f.w.events("PaymentSettled", payment)).isZero();
    }

    @Test
    void aWrongPostingOnASettledPaymentIsEscalatedNotRefunded() throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "INR");
        f.w.jdbc.update("UPDATE payment SET status = 'SETTLED' WHERE payment_id = ?", payment);
        provider(40000, "INR");

        f.verifier.sweep(10);

        assertThat(f.row(payment).get("escalation_reason")).isEqualTo("MISMATCH_UNREFUNDABLE");
        assertThat(f.row(payment).get("escalated_at")).isNotNull();
        assertThat(f.refunds(payment)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"404", "processing", "failed", "503"})
    void aVerificationThatNeverGetsAnAnswerIsEscalatedAfterTheBound(String answer) throws Exception {
        UUID payment = f.captured();
        wrongAmountWebhook(payment, 40000, "INR");
        switch (answer) {
            case "404" -> f.w.stub.raw("by-reference", 404, "{\"code\":\"NOT_FOUND\",\"message\":\"none\"}");
            case "503" -> f.w.stub.raw("by-reference", 503, "{\"code\":\"DOWN\",\"message\":\"x\"}");
            default -> f.w.stub.raw("by-reference", 200, "{\"paymentId\":\"" + Webhooks.PROVIDER_PAYMENT
                    + "\",\"reference\":\"" + StubProvider.EXAMPLE_REFERENCE + "\",\"status\":\"" + answer
                    + "\",\"amountMinor\":45000,\"currency\":\"INR\",\"attention\":false"
                    + ("failed".equals(answer) ? ",\"failureCode\":\"DECLINED\"" : "") + "}");
        }

        // below the bound: retried, quietly, with no escalation yet
        f.w.jdbc.update("UPDATE payment SET retry_count = 5 WHERE payment_id = ?", payment);
        f.verifier.sweep(10);
        assertThat(f.row(payment).get("escalated_at")).isNull();
        assertThat(f.row(payment).get("verify_due_at")).isNotNull();

        // at the bound: listed for a human, verification stops, still nothing refunded or settled
        f.w.jdbc.update("UPDATE payment SET retry_count = 20, verify_due_at = now() - interval '1 second', "
                + "lease_owner = NULL, lease_expires_at = NULL WHERE payment_id = ?", payment);
        f.verifier.sweep(10);

        var row = f.row(payment);
        assertThat(row.get("escalation_reason")).isEqualTo("VERIFY_INCONCLUSIVE");
        assertThat(row.get("escalated_at")).isNotNull();
        assertThat(row.get("verify_due_at")).isNull();
        assertThat(row.get("status")).isEqualTo("CAPTURED");
        assertThat(f.refunds(payment)).isZero();
        assertThat(f.w.events("PaymentSettled", payment)).isZero();
    }
}
