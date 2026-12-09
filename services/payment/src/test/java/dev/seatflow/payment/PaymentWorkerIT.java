package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.StubProvider;
import dev.seatflow.payment.testsupport.WorkerFixture;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The charge worker against a real Postgres and the contract stub of the provider (RFC 0002 5.2, 6.5, X4, X5). */
class PaymentWorkerIT {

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
        f.stub.delay(0);
    }

    @Test
    void createSucceededMovesToCapturedNeverSettled() {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        f.stub.create("create-succeeded");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        var row = f.jdbc.queryForMap("SELECT provider_payment_id, ledger_txn_id, captured_at, settled_via "
                + "FROM payment WHERE payment_id = ?", payment);
        assertThat(row.get("provider_payment_id")).hasToString("9a000000-0000-4000-8000-000000000001");
        assertThat(row.get("ledger_txn_id")).hasToString("7e000000-0000-4000-8000-000000000001");
        assertThat(row.get("captured_at")).isNotNull();
        assertThat(row.get("settled_via")).isNull();
        assertThat(f.events("PaymentCaptured", payment)).isEqualTo(1);
        assertThat(f.events("PaymentSettled", payment)).isZero();
        assertThat(f.events("LedgerTransactionPosted", payment)).isZero();

        // the request is exactly the contract: bearer key, the booking's own key, reference, deadline, metadata
        assertThat(f.stub.creates()).hasSize(1);
        var call = f.stub.creates().get(0);
        assertThat(call.header("Idempotency-Key")).isEqualTo("booking:" + booking + ":charge");
        assertThat(call.header("Authorization")).isEqualTo("Bearer " + StubProvider.API_KEY);
        assertThat(call.body()).contains("\"reference\":\"" + booking + "\"").contains("\"captureBy\":\"")
                .contains("\"bookingId\":\"" + booking + "\"").contains("\"correlationId\"").contains("\"causationId\"")
                .contains("\"traceId\"").contains(WorkerFixture.CARD_TOKEN);
        // no card data in any event
        assertThat(f.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body::text LIKE '%tok_%'", Integer.class))
                .isZero();
    }

    @Test
    void capturedIsSettledOnlyByTheStatusQueryAfterTheGrace() {
        UUID payment = f.initiated();
        f.stub.create("create-succeeded");
        f.stub.byReference("status-by-reference");
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("CAPTURED");

        f.worker.tick();                                        // still inside the 5 s grace: no query, no change
        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.stub.calls("GET", "/v1/payments/by-reference/")).isEmpty();

        f.jdbc.update("UPDATE payment SET captured_at = now() - interval '6 seconds', "
                + "next_retry_at = now() - interval '1 second' WHERE payment_id = ?", payment);
        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("SETTLED");
        assertThat(f.jdbc.queryForObject("SELECT settled_via FROM payment WHERE payment_id = ?", String.class, payment))
                .isEqualTo("STATUS_QUERY");
        assertThat(f.jdbc.queryForObject("SELECT card_token FROM payment WHERE payment_id = ?", String.class, payment))
                .isNull();
        assertThat(f.events("LedgerTransactionPosted", payment)).isEqualTo(1);
        assertThat(f.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.stub.creates()).hasSize(1);
    }

    @Test
    void crashAfterInitiated() {
        UUID payment = f.initiated();
        f.deadWorker(payment);                                  // a worker claimed it and died: its lease ran out
        f.stub.create("create-succeeded");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.stub.creates()).hasSize(1);
    }

    @Test
    void crashDuringProviderCallIsFoundByLeaseExpiryThenQueried() {
        UUID payment = f.initiated();
        // the worker moved the row to CAPTURE_PENDING and the request may or may not have left: it died
        f.jdbc.update("UPDATE payment SET status = 'CAPTURE_PENDING', lease_owner = 'dead-worker', "
                + "lease_expires_at = now() - interval '1 second' WHERE payment_id = ?", payment);
        f.stub.byReference("status-by-reference");

        f.worker.tick();                                        // P4 only: no provider call in the same pass
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.events("PaymentOutcomeUnknown", payment)).isEqualTo(1);
        assertThat(f.stub.calls()).isEmpty();

        f.due(payment);
        f.worker.tick();                                        // the query finds the posted payment
        assertThat(f.status(payment)).isEqualTo("SETTLED");
        assertThat(f.stub.calls("GET", "/v1/payments/by-reference/")).hasSize(1);
        assertThat(f.stub.creates()).isEmpty();
    }

    @Test
    void noSecondCreateAfterPayByTheReferenceIsResolved() {
        UUID payment = f.initiated();
        f.jdbc.update("UPDATE payment SET status = 'UNKNOWN' WHERE payment_id = ?", payment);
        f.payByPassed(payment);
        f.stub.byReference("by-reference-not-found");
        f.stub.resolve("resolve-tombstoned");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("FAILED");
        assertThat(f.failureCode(payment)).isEqualTo("REFERENCE_TOMBSTONED");
        assertThat(f.stub.creates()).isEmpty();
        assertThat(f.stub.calls("POST", "/v1/payments/by-reference/")).hasSize(1);
        assertThat(f.events("PaymentFailed", payment)).isEqualTo(1);
        assertThat(f.jdbc.queryForObject("SELECT card_token FROM payment WHERE payment_id = ?", String.class, payment))
                .isNull();
    }

    @Test
    void stillProcessingAfterPayByIsResolvedToo() {
        UUID payment = f.initiated();
        f.jdbc.update("UPDATE payment SET status = 'UNKNOWN' WHERE payment_id = ?", payment);
        f.payByPassed(payment);
        f.stub.byReference("create-processing");
        f.stub.resolve("resolve-failed");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("FAILED");
        assertThat(f.stub.creates()).isEmpty();
    }

    @Test
    void notFoundInTimeResendsWithTheSameKey() {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        f.jdbc.update("UPDATE payment SET status = 'UNKNOWN' WHERE payment_id = ?", payment);
        f.stub.byReference("by-reference-not-found");
        f.stub.create("create-succeeded");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.stub.creates()).hasSize(1);
        assertThat(f.stub.creates().get(0).header("Idempotency-Key")).isEqualTo("booking:" + booking + ":charge");
    }

    @Test
    void neverChargesAFlaggedBookingAfterANotFoundQuery() {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        f.jdbc.update("UPDATE payment SET status = 'UNKNOWN' WHERE payment_id = ?", payment);
        f.jdbc.update("INSERT INTO booking_flag (booking_id, reason, payment_id) VALUES (?, 'COMPENSATING', ?)",
                booking, payment);
        f.stub.byReference("by-reference-not-found");
        f.stub.resolve("resolve-tombstoned");
        f.stub.create("create-succeeded");

        f.worker.tick();

        assertThat(f.stub.creates()).isEmpty();                 // never a charge on a compensated booking
        assertThat(f.stub.calls("POST", "/v1/payments/by-reference/")).hasSize(1);
        assertThat(f.status(payment)).isEqualTo("FAILED");
    }

    @Test
    void aFlaggedOrExpiredInitiatedPaymentIsNeverSent() {
        UUID flagged = f.initiated();
        f.jdbc.update("INSERT INTO booking_flag (booking_id, reason, payment_id) VALUES (?, 'COMPENSATING', ?)",
                f.bookingOf(flagged), flagged);
        UUID expired = f.initiated();
        f.payByPassed(expired);
        f.stub.create("create-succeeded");

        f.worker.tick();

        assertThat(f.status(flagged)).isEqualTo("FAILED");
        assertThat(f.failureCode(flagged)).isEqualTo("BOOKING_CLOSED");
        assertThat(f.status(expired)).isEqualTo("FAILED");
        assertThat(f.failureCode(expired)).isEqualTo("PAY_BY_EXPIRED");
        assertThat(f.stub.calls()).isEmpty();
        assertThat(f.events("PaymentFailed", flagged)).isEqualTo(1);
    }

    @Test
    void nonDefinitiveAnswersStayUnknownNeverFailed() {
        List<String[]> answers = List.of(
                new String[] {"401", "{\"code\":\"BAD_KEY\",\"message\":\"x\"}"},
                new String[] {"403", "{\"code\":\"FORBIDDEN\",\"message\":\"x\"}"},
                new String[] {"404", "{\"code\":\"NOT_FOUND\",\"message\":\"x\"}"},
                new String[] {"408", "{\"code\":\"TIMEOUT\",\"message\":\"x\"}"},
                new String[] {"429", "{\"code\":\"RATE_LIMITED\",\"message\":\"x\"}"},
                new String[] {"409", "{\"code\":\"IDEMPOTENCY_CONFLICT\",\"message\":\"x\"}"},
                new String[] {"409", "{\"code\":\"REFERENCE_ALREADY_USED\",\"message\":\"x\"}"},
                new String[] {"409", "{\"code\":\"KEY_MISMATCH\",\"message\":\"x\"}"},
                new String[] {"400", "{\"code\":\"INVALID_REQUEST\",\"message\":\"x\"}"},
                new String[] {"500", "{\"code\":\"INTERNAL\",\"message\":\"x\"}"},
                new String[] {"503", ""},
                new String[] {"201", "{\"nonsense\":true}"});
        for (String[] answer : answers) {
            f.park();
            UUID payment = f.initiated();
            f.stub.raw("create", Integer.parseInt(answer[0]), answer[1]);
            f.worker.tick();
            assertThat(f.status(payment)).as("create answered %s %s", answer[0], answer[1]).isEqualTo("UNKNOWN");
            assertThat(f.failureCode(payment)).isNull();

            // and a query that answers the same stays unknown too
            f.stub.raw("by-reference", Integer.parseInt(answer[0]), answer[1]);
            f.due(payment);
            f.worker.tick();
            assertThat(f.status(payment)).as("query answered %s %s", answer[0], answer[1]).isEqualTo("UNKNOWN");
            if (!answer[0].equals("404")) {          // a 404 by reference means "none": a resend is right
                assertThat(f.stub.creates()).as("no second charge on an uncertain query").hasSize(1);
            }
        }
    }

    @Test
    void processingMovesToUnknownAndKeepsTheKey() {
        UUID payment = f.initiated();
        f.stub.create("create-processing");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.events("PaymentOutcomeUnknown", payment)).isEqualTo(1);
        assertThat(f.jdbc.queryForObject("SELECT card_token FROM payment WHERE payment_id = ?", String.class, payment))
                .isEqualTo(WorkerFixture.CARD_TOKEN);        // still needed for a resend with the same key
    }

    @Test
    void declineFailsDefinitivelyAndDropsTheToken() {
        UUID payment = f.initiated();
        f.stub.create("create-failed");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("FAILED");
        assertThat(f.failureCode(payment)).isEqualTo("DECLINED");
        assertThat(f.jdbc.queryForObject("SELECT card_token FROM payment WHERE payment_id = ?", String.class, payment))
                .isNull();
        assertThat(f.events("PaymentFailed", payment)).isEqualTo(1);
        assertThat(f.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body::text LIKE '%tok_%'", Integer.class))
                .isZero();
    }

    @Test
    void aDeclinedStatusInAHttp200IsAlsoDefinitive() {
        UUID payment = f.initiated();
        f.stub.raw("create", 200, "{\"paymentId\":\"9a000000-0000-4000-8000-000000000001\",\"reference\":\"" + StubProvider.EXAMPLE_REFERENCE + "\","
                + "\"status\":\"DECLINED\",\"amountMinor\":45000,\"currency\":\"INR\"}");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("FAILED");
        assertThat(f.failureCode(payment)).isEqualTo("DECLINED");
    }

    @Test
    void closedListAnswersFail() {
        for (String fixture : List.of("create-capture-deadline-passed", "create-invalid-token",
                "create-reference-tombstoned")) {
            f.park();
            UUID payment = f.initiated();
            f.stub.create(fixture);
            f.worker.tick();
            assertThat(f.status(payment)).as(fixture).isEqualTo("FAILED");
        }
    }

    @Test
    void aSucceededAnswerForAnotherAmountIsNeverAcceptedAsPaid() {
        UUID payment = f.initiated();
        f.stub.raw("create", 201, "{\"paymentId\":\"9a000000-0000-4000-8000-000000000001\",\"reference\":\"" + StubProvider.EXAMPLE_REFERENCE + "\","
                + "\"status\":\"succeeded\",\"amountMinor\":44999,\"currency\":\"INR\","
                + "\"ledgerTransactionId\":\"7e000000-0000-4000-8000-000000000001\"}");
        // the verifying query (run by the same tick) cannot answer: nothing is decided, nothing refunded
        f.stub.raw("by-reference", 503, "{\"code\":\"DOWN\",\"message\":\"x\"}");

        f.worker.tick();

        // quarantined for verification (P10 is applied by MismatchVerifier): never CAPTURED, never SETTLED
        assertThat(f.status(payment)).isEqualTo("CAPTURE_PENDING");
        assertThat(f.jdbc.queryForObject("SELECT verify_due_at IS NOT NULL FROM payment WHERE payment_id = ?",
                Boolean.class, payment)).isTrue();
        assertThat(f.events("PaymentCaptured", payment)).isZero();
        assertThat(f.events("PaymentSettled", payment)).isZero();
    }

    @Test
    void aSucceededAnswerWithoutALedgerTransactionIsNeverAccepted() {
        UUID payment = f.initiated();
        f.stub.raw("create", 201, "{\"paymentId\":\"9a000000-0000-4000-8000-000000000001\",\"reference\":\"" + StubProvider.EXAMPLE_REFERENCE + "\","
                + "\"status\":\"succeeded\",\"amountMinor\":45000,\"currency\":\"INR\"}");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("CAPTURE_PENDING");
        assertThat(f.events("PaymentCaptured", payment)).isZero();
    }

    @Test
    void aSettleOnAClosedBookingCreatesTheFullRefundInTheSameTransaction() {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        f.jdbc.update("UPDATE payment SET status = 'UNKNOWN', refund_on_settle = true WHERE payment_id = ?", payment);
        f.jdbc.update("INSERT INTO booking_flag (booking_id, reason, payment_id) VALUES (?, 'COMPENSATING', ?)",
                booking, payment);
        f.stub.byReference("status-by-reference");

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("SETTLED");
        assertThat(f.jdbc.queryForObject("SELECT amount_paise FROM refund WHERE booking_id = ?", Long.class, booking))
                .isEqualTo(WorkerFixture.AMOUNT);
        assertThat(f.events("RefundCreated", payment)).isEqualTo(1);
        // the same label as BookingEventConsumer and OwedRefunds use for a closed booking
        assertThat(f.jdbc.queryForObject("SELECT trigger FROM refund WHERE booking_id = ?", String.class, booking))
                .isEqualTo("COMPENSATION");
    }

    @Test
    void theWorkerRunsTheOwedRefundSweep() {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        // settled while the booking was compensating, and the refund was never created
        f.jdbc.update("UPDATE payment SET status = 'SETTLED', refund_on_settle = true, next_retry_at = NULL "
                + "WHERE payment_id = ?", payment);

        f.worker.tick();

        assertThat(f.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id = ?", Integer.class, booking))
                .isEqualTo(1);
    }

    @Test
    void aPaymentThatWasNeverClaimedDueLaterIsLeftAlone() {
        UUID payment = f.initiated();
        f.jdbc.update("UPDATE payment SET next_retry_at = now() + interval '1 hour' WHERE payment_id = ?", payment);
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("INITIATED");
        assertThat(f.stub.calls()).isEmpty();
        assertThat(Instant.now()).isNotNull();
    }

    // ---- identity of the provider's object: invariant 2 negatives and failed answers (review I4, I5) ----

    private static final String OTHER_REF = "c0000000-0000-4000-8000-0000000000ff";
    private static final String PAY = "9a000000-0000-4000-8000-000000000001";
    private static final String TXN = "7e000000-0000-4000-8000-000000000001";

    private static String body(String reference, String status, long amount, String currency, String payment,
                               String txn) {
        return "{\"paymentId\":\"" + payment + "\",\"reference\":\"" + reference + "\",\"status\":\"" + status
                + "\",\"amountMinor\":" + amount + ",\"currency\":\"" + currency + "\""
                + (txn == null ? "" : ",\"ledgerTransactionId\":\"" + txn + "\"") + "}";
    }

    private UUID unknown() {
        UUID payment = f.initiated();
        f.jdbc.update("UPDATE payment SET status = 'UNKNOWN' WHERE payment_id = ?", payment);
        return payment;
    }

    private void neverPaid(UUID payment) {
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.events("PaymentSettled", payment)).isZero();
        assertThat(f.events("PaymentCaptured", payment)).isZero();
        assertThat(f.events("LedgerTransactionPosted", payment)).isZero();
    }

    @Test
    void aSucceededAnswerForAnotherReferenceNeverSettles() {
        UUID payment = unknown();
        f.stub.raw("by-reference", 200, body(OTHER_REF, "succeeded", 45000, "INR", PAY, TXN));
        f.worker.tick();
        neverPaid(payment);
    }

    @Test
    void aSucceededAnswerInAnotherCurrencyNeverSettles() {
        UUID payment = unknown();
        f.stub.raw("by-reference", 200, body(StubProvider.EXAMPLE_REFERENCE, "succeeded", 45000, "USD", PAY, TXN));
        f.worker.tick();
        // the verifying query of the same tick confirms the other currency: P10 (a mismatched payment, never settled)
        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.jdbc.queryForObject("SELECT escalation_reason FROM payment WHERE payment_id = ?", String.class,
                payment)).isEqualTo("MISMATCH");
        assertThat(f.events("PaymentSettled", payment)).isZero();
        assertThat(f.events("LedgerTransactionPosted", payment)).isZero();
        assertThat(f.events("PaymentMismatched", payment)).isEqualTo(1);
        assertThat(f.events("PaymentCaptured", payment)).isZero();
        assertThat(f.jdbc.queryForObject("SELECT card_token FROM payment WHERE payment_id = ?", String.class, payment))
                .isNull();
        // the USD posting cannot go back through the INR provider: the refund is recorded and escalated
        var refund = f.jdbc.queryForMap("SELECT amount_paise, reserved_paise, status FROM refund WHERE payment_id = ?",
                payment);
        assertThat(refund.get("amount_paise")).isEqualTo(45000L);
        assertThat(refund.get("reserved_paise")).isEqualTo(0L);
        assertThat(refund.get("status")).isEqualTo("FAILED_ESCALATED");
    }

    @Test
    void aDifferentLedgerTransactionThanTheStoredOneNeverSettles() {
        UUID payment = unknown();
        f.jdbc.update("UPDATE payment SET ledger_txn_id = '7e000000-0000-4000-8000-0000000000aa' WHERE payment_id = ?",
                payment);
        f.stub.raw("by-reference", 200, body(StubProvider.EXAMPLE_REFERENCE, "succeeded", 45000, "INR", PAY, TXN));
        f.worker.tick();
        neverPaid(payment);
    }

    @Test
    void aDifferentProviderPaymentThanTheStoredOneNeverSettles() {
        UUID payment = unknown();
        f.jdbc.update("UPDATE payment SET provider_payment_id = '9a000000-0000-4000-8000-0000000000bb' "
                + "WHERE payment_id = ?", payment);
        f.stub.raw("by-reference", 200, body(StubProvider.EXAMPLE_REFERENCE, "succeeded", 45000, "INR", PAY, TXN));
        f.worker.tick();
        neverPaid(payment);
    }

    @Test
    void aFailedAnswerForAnotherReferenceDoesNotFailThePayment() {
        UUID payment = unknown();
        f.stub.raw("by-reference", 200, body(OTHER_REF, "failed", 45000, "INR", PAY, null));
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.events("PaymentFailed", payment)).isZero();
        assertThat(f.jdbc.queryForObject("SELECT card_token FROM payment WHERE payment_id = ?", String.class, payment))
                .isEqualTo(WorkerFixture.CARD_TOKEN);
    }

    @Test
    void aFailedAnswerForAnotherProviderPaymentDoesNotFailThePayment() {
        UUID payment = unknown();
        f.jdbc.update("UPDATE payment SET provider_payment_id = '9a000000-0000-4000-8000-0000000000bb' "
                + "WHERE payment_id = ?", payment);
        f.stub.raw("by-reference", 200, body(StubProvider.EXAMPLE_REFERENCE, "failed", 45000, "INR", PAY, null));
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.events("PaymentFailed", payment)).isZero();
    }

    @Test
    void aFailedResolveForAnotherReferenceDoesNotFailThePayment() {
        UUID payment = unknown();
        f.payByPassed(payment);
        f.stub.byReference("by-reference-not-found");
        f.stub.raw("resolve", 200, body(OTHER_REF, "failed", 45000, "INR", PAY, null));
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
    }

    // ---- lease (review I3) ----

    @Test
    void aRowWhoseLeaseIsNotOursIsNotActedOn() {
        UUID payment = f.initiated();
        f.stub.create("create-succeeded");
        f.jdbc.update("UPDATE payment SET lease_owner = 'another-replica', "
                + "lease_expires_at = now() + interval '30 seconds' WHERE payment_id = ?", payment);

        f.worker.handle(payment);                               // claimed long ago, lease since taken

        assertThat(f.status(payment)).isEqualTo("INITIATED");
        assertThat(f.stub.calls()).isEmpty();
    }

    @Test
    void aRowWhoseLeaseExpiredIsNotActedOn() {
        UUID payment = f.initiated();
        f.stub.create("create-succeeded");
        f.deadWorker(payment);                                  // lease ran out and nobody re-claimed it yet

        f.worker.handle(payment);

        assertThat(f.status(payment)).isEqualTo("INITIATED");
        assertThat(f.stub.calls()).isEmpty();
    }

    // ---- the flag that lands after the resend gate (review M1) ----

    @Test
    void aFlagWrittenWhileTheChargeIsInFlightEndsInTheFullRefund() {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        f.stub.create("create-succeeded");
        f.stub.byReference("status-by-reference");
        f.stub.onCreate(() -> {                                 // BookingCompensating lands during the provider call
            f.jdbc.update("INSERT INTO booking_flag (booking_id, reason, payment_id) VALUES (?, 'COMPENSATING', ?)",
                    booking, payment);
            f.jdbc.update("UPDATE payment SET refund_on_settle = true WHERE payment_id = ?", payment);
        });

        f.worker.tick();
        f.stub.onCreate(null);

        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.stub.creates()).hasSize(1);                // exactly one charge, no second one

        f.jdbc.update("UPDATE payment SET captured_at = now() - interval '6 seconds', "
                + "next_retry_at = now() - interval '1 second' WHERE payment_id = ?", payment);
        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("SETTLED");
        assertThat(f.jdbc.queryForObject("SELECT amount_paise FROM refund WHERE booking_id = ?", Long.class, booking))
                .isEqualTo(WorkerFixture.AMOUNT);
    }
}
