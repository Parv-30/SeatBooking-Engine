package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Sweeps;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 6.7: with every payment event withheld, Payment's record moves the booking the same way. */
@Testcontainers
class MissingEventIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES, "--booking.sweep.batch=1", "--booking.sweep.budget=60s",
                // the outage test must not leave the breaker open for the others
                "--resilience4j.circuitbreaker.instances.payment.minimum-number-of-calls=1000");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    /** Bookings of earlier tests are not looked at again, and their tickets do not block these seats. */
    @BeforeEach
    void park() {
        h.jdbc.update("UPDATE booking SET payment_requested_at = now() WHERE status IN "
                + "('AWAITING_PAYMENT', 'PAYMENT_UNKNOWN')");
        h.jdbc.update("UPDATE saga_state SET status = 'DONE'");
        h.voidAllTickets();
    }

    private UUID waiting(String hold) throws Exception {
        UUID id = h.paying(hold, "A1", "A2");
        h.requestedAgo(id, "61 seconds");
        return id;
    }

    private ObjectNode settled(UUID id) {
        return h.payment.report(id, "SETTLED", h.amount(id)).put("ledgerTransactionId", UUID.randomUUID().toString());
    }

    private ObjectNode mismatch(UUID id) {
        ObjectNode report = h.payment.report(id, "CAPTURED", h.amount(id)).put("escalationReason", "MISMATCH")
                .put("postedPaise", 100).put("postedCurrency", "INR")
                .put("ledgerTransactionId", UUID.randomUUID().toString());
        return report;
    }

    private static void refund(ObjectNode report, String status, long amount) {
        report.putObject("refund").put("refundId", UUID.randomUUID().toString()).put("status", status)
                .put("amountPaise", amount);
    }

    private void again(UUID id) {
        h.jdbc.update("UPDATE sweep_state SET next_at = now() WHERE booking_id = ?", id);
        h.missingEvents().tick();
    }

    @Test
    void aLostSettlementReachesConfirmingSeatsAndThenConfirmed() throws Exception {
        UUID id = waiting("hold-me-settled");
        settled(id);

        h.missingEvents().tick();

        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
        h.sweepUntilQuiet(3);
        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(h.tickets(id)).isEqualTo(2);
        assertThat(h.count(id, "BookingConfirmed")).isEqualTo(1);
    }

    @Test
    void paymentIsNotAskedWithinTheFirstMinuteNorOnEveryTick() throws Exception {
        UUID id = h.paying("hold-me-fresh", "A1", "A2");
        h.requestedAgo(id, "50 seconds");
        h.payment.report(id, "INITIATED", h.amount(id));
        h.missingEvents().tick();
        assertThat(h.payment.reads(id)).isZero();

        h.requestedAgo(id, "61 seconds");
        h.missingEvents().tick();
        h.missingEvents().tick();

        assertThat(h.payment.reads(id)).isEqualTo(1);
    }

    /** The 60 s before Payment is asked and the 10 s before a confirm is made due, as configured. */
    @Test
    void theAgesAreExact() throws Exception {
        UUID waiting = h.paying("hold-me-exact", "A1", "A2");
        h.payment.report(waiting, "INITIATED", h.amount(waiting));
        UUID confirming = h.confirming("hold-me-exact-confirm", "B1", "B2");
        h.jdbc.update("UPDATE saga_state SET next_retry_at = now() + interval '1 hour' WHERE booking_id = ?", confirming);
        String due = "SELECT next_retry_at < now() + interval '1 minute' FROM saga_state WHERE booking_id = ?";
        String settled = "UPDATE booking SET payment_settled_at = now() - ?::interval WHERE booking_id = ?";

        Sweeps.atOneInstant(h, () -> {
            h.requestedAgo(waiting, "60 seconds");
            h.jdbc.update(settled, "10 seconds", confirming);
            h.missingEvents().tick();
            assertThat(h.payment.reads(waiting)).isZero();
            assertThat(h.jdbc.queryForObject(due, Boolean.class, confirming)).isFalse();

            h.requestedAgo(waiting, "60.001 seconds");
            h.jdbc.update(settled, "10.001 seconds", confirming);
            h.missingEvents().tick();
            assertThat(h.payment.reads(waiting)).isEqualTo(1);
            assertThat(h.jdbc.queryForObject(due, Boolean.class, confirming)).isTrue();
        });
    }

    @Test
    void aMismatchReachesCompensating() throws Exception {
        UUID id = waiting("hold-me-mismatch");
        mismatch(id);

        h.missingEvents().tick();

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.count(id, "BookingCompensating")).isEqualTo(1);
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("release_reason", "PAYMENT_MISMATCH");
        assertThat(h.seat.confirmCalls(id)).isEmpty();
    }

    /** The refund's events were ignored while the booking still waited: the record's refund is applied with B16. */
    @Test
    void aRefundThatOvertookTheMismatchIsAppliedToo() throws Exception {
        UUID refunded = waiting("hold-me-refunded");
        refund(mismatch(refunded), "SETTLED", 100);
        UUID pending = waiting("hold-me-refunding");
        refund(mismatch(pending), "PENDING", 100);
        UUID rejected = waiting("hold-me-rejected");
        refund(mismatch(rejected), "FAILED_ESCALATED", 100);

        h.missingEvents().tick();

        assertThat(h.status(refunded)).isEqualTo("REFUNDED");
        assertThat(h.payload(refunded, "BookingRefunded").path("refundedPaise").asLong()).isEqualTo(100);
        assertThat(h.status(pending)).isEqualTo("REFUND_PENDING");
        assertThat(h.booking(pending)).containsEntry("refund_status", "PENDING");
        assertThat(h.status(rejected)).isEqualTo("COMPENSATING");
        assertThat(h.booking(rejected)).containsEntry("refund_status", "FAILED_ESCALATED");
    }

    @Test
    void aSettledRecordThatMustNotConfirmNeverDoes() throws Exception {
        UUID wrongAmount = waiting("hold-me-amount");
        settled(wrongAmount).put("amountPaise", h.amount(wrongAmount) - 1);
        UUID forced = waiting("hold-me-forced");
        settled(forced).put("refundForced", true);
        UUID returning = waiting("hold-me-returning");
        refund(settled(returning), "REQUESTED", h.amount(returning));
        UUID noLedger = waiting("hold-me-noledger");
        h.payment.report(noLedger, "SETTLED", h.amount(noLedger));
        double alerts = h.alerts("settled_without_ledger_transaction");

        h.missingEvents().tick();

        assertThat(h.status(wrongAmount)).isEqualTo("COMPENSATING");
        assertThat(h.status(forced)).isEqualTo("COMPENSATING");
        assertThat(h.status(returning)).isEqualTo("REFUND_PENDING");
        assertThat(h.status(noLedger)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.alerts("settled_without_ledger_transaction")).isEqualTo(alerts + 1);
        for (UUID id : new UUID[] {wrongAmount, forced, returning, noLedger}) {
            assertThat(h.events(id)).doesNotContain("BookingConfirmed");
            assertThat(h.seat.confirmCalls(id)).isEmpty();
        }
    }

    @Test
    void aFailureFailsAndAnUnknownOutcomeStaysUnknown() throws Exception {
        UUID failed = waiting("hold-me-failed");
        h.payment.report(failed, "FAILED", h.amount(failed)).put("failureCode", "CARD_DECLINED");
        UUID unknown = waiting("hold-me-unknown");
        h.payment.report(unknown, "UNKNOWN", h.amount(unknown));

        h.missingEvents().tick();
        again(unknown);

        assertThat(h.status(failed)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.booking(failed)).containsEntry("status_reason", "CARD_DECLINED").containsEntry("card_token", null);
        assertThat(h.status(unknown)).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(h.count(unknown, "PaymentUnknown")).isEqualTo(1);
        assertThat(h.events(unknown)).doesNotContain("BookingFailed");
    }

    @Test
    void inFlightNoPaymentAndNoAnswerChangeNothing() throws Exception {
        UUID initiated = waiting("hold-me-initiated");
        h.payment.report(initiated, "INITIATED", h.amount(initiated));
        UUID captured = waiting("hold-me-captured");
        h.payment.report(captured, "CAPTURED", h.amount(captured));
        // Booking asked to pay but Payment never got the create: 404
        UUID absent = h.awaitingPayment("hold-me-absent", "B1", "B2");
        h.payment.queueCreate("500");
        assertThat(h.pay(CheckoutHarness.USER, absent, "tok_neverarrived0").status()).isEqualTo(202);
        h.runner().runNow(absent, CheckoutHarness.shortWait());
        h.requestedAgo(absent, "61 seconds");

        h.missingEvents().tick();

        for (UUID id : new UUID[] {initiated, captured, absent}) {
            assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
            assertThat(h.payment.reads(id)).isEqualTo(1);
        }

        settled(initiated);
        h.payment.stop();
        try {
            again(initiated);
            assertThat(h.status(initiated)).isEqualTo("AWAITING_PAYMENT");
            assertThat(h.jdbc.queryForObject("SELECT failures FROM sweep_state WHERE booking_id = ? "
                    + "AND sweep = 'MISSING_EVENT'", Integer.class, initiated)).isEqualTo(1);
        } finally {
            h.payment.restart();
        }
        again(initiated);
        assertThat(h.status(initiated)).isEqualTo("CONFIRMING_SEATS");
    }

    @Test
    void aRecordOfAnotherPaymentFailsThatBookingOnly() throws Exception {
        UUID poisoned = waiting("hold-me-poisoned");
        settled(poisoned).put("paymentId", UUID.randomUUID().toString());
        UUID healthy = h.paying("hold-me-healthy", "B1", "B2");
        h.requestedAgo(healthy, "61 seconds");
        h.requestedAgo(poisoned, "90 seconds");
        settled(healthy);

        h.missingEvents().tick();

        assertThat(h.status(poisoned)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.status(healthy)).isEqualTo("CONFIRMING_SEATS");
    }

    @Test
    void aConfirmOlderThanTenSecondsIsMadeDue() throws Exception {
        UUID old = h.confirming("hold-me-redrive", "A1", "A2");
        UUID young = h.confirming("hold-me-young", "B1", "B2");
        UUID stopped = h.confirming("hold-me-stopped", "B2", "B3");
        h.jdbc.update("UPDATE saga_state SET next_retry_at = now() + interval '1 hour' WHERE booking_id IN (?, ?)",
                old, young);
        h.jdbc.update("UPDATE saga_state SET status = 'STUCK', next_retry_at = NULL WHERE booking_id = ?", stopped);
        h.jdbc.update("UPDATE booking SET payment_settled_at = now() - interval '11 seconds' WHERE booking_id IN (?, ?)",
                old, stopped);

        h.missingEvents().tick();

        assertThat(h.jdbc.queryForObject("SELECT next_retry_at <= now() FROM saga_state WHERE booking_id = ?",
                Boolean.class, old)).isTrue();
        assertThat(h.jdbc.queryForObject("SELECT next_retry_at > now() FROM saga_state WHERE booking_id = ?",
                Boolean.class, young)).isTrue();
        assertThat(h.saga(stopped)).containsEntry("next_retry_at", null);
        h.sweepUntilQuiet(3);
        assertThat(h.status(old)).isEqualTo("CONFIRMED");
        assertThat(h.status(young)).isEqualTo("CONFIRMING_SEATS");
    }
}
