package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 6.7 and F39: every refund that is owed is eventually asked for, whatever event was lost. */
@Testcontainers
class RefundObligationSweepIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static final ObjectMapper JSON = new ObjectMapper();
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
        h.jdbc.update("INSERT INTO sweep_state (booking_id, sweep, next_at) SELECT booking_id, 'REFUND_OBLIGATION', "
                + "now() + interval '1 day' FROM booking ON CONFLICT (booking_id, sweep) DO UPDATE "
                + "SET next_at = EXCLUDED.next_at");
        h.jdbc.update("UPDATE saga_state SET status = 'DONE'");
        h.voidAllTickets();
    }

    private static void age(UUID id, String interval) {
        h.jdbc.update("UPDATE booking SET updated_at = now() - ?::interval WHERE booking_id = ?", interval, id);
    }

    private static void lookAgain(UUID id) {
        h.jdbc.update("UPDATE sweep_state SET next_at = now() WHERE booking_id = ?", id);
        h.refunds().tick();
    }

    private static void sweep(UUID id) {
        age(id, "61 seconds");
        lookAgain(id);
    }

    /** COMPENSATING by B12: the seats expired under a requested payment. */
    private static UUID compensating(String hold) throws Exception {
        h.voidAllTickets();
        UUID id = h.paying(hold, "A1", "A2");
        h.deliver(Events.seatsExpired(id, h.versions(id)));
        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        return id;
    }

    private static UUID cancelled(String hold, boolean released) throws Exception {
        h.voidAllTickets();
        UUID id = h.confirmed(hold, "A1", "A2");
        assertThat(h.cancel(CheckoutHarness.USER, id, UUID.randomUUID().toString(), 45000).status()).isEqualTo(202);
        if (released) {
            h.runner().runNow(id, CheckoutHarness.shortWait());
            assertThat(h.status(id)).isEqualTo("CANCELLED");
        }
        return id;
    }

    private static ObjectNode settledRecord(UUID id) {
        return h.payment.report(id, "SETTLED", h.amount(id)).put("ledgerTransactionId", UUID.randomUUID().toString());
    }

    private static void refund(ObjectNode report, String status, long amount) {
        report.putObject("refund").put("refundId", UUID.randomUUID().toString()).put("status", status)
                .put("amountPaise", amount);
    }

    private static List<JsonNode> sent(UUID id, String type) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (String body : h.jdbc.queryForList("SELECT body::text FROM outbox WHERE aggregate_id = ? "
                + "AND body->>'type' = ? ORDER BY id", String.class, id.toString(), type)) {
            out.add(JSON.readTree(body));
        }
        return out;
    }

    private static long secondsUntilNextLook(UUID id) {
        return h.jdbc.queryForObject("SELECT round(extract(epoch FROM next_at - now())) FROM sweep_state "
                + "WHERE booking_id = ? AND sweep = 'REFUND_OBLIGATION'", Long.class, id);
    }

    @Test
    void aLostRefundRequestOfACancellationIsIssuedAgain() throws Exception {
        for (boolean released : new boolean[] {false, true}) {
            UUID id = cancelled("hold-ro-lost-" + released, released);
            settledRecord(id);

            sweep(id);

            List<JsonNode> requests = sent(id, "RefundRequested");
            assertThat(requests).hasSize(2);
            assertThat(requests.get(1).path("eventId").asText()).isNotEqualTo(requests.get(0).path("eventId").asText());
            JsonNode first = requests.get(0).path("payload");
            JsonNode again = requests.get(1).path("payload");
            assertThat(again.path("reissue").asBoolean()).isTrue();
            for (String field : new String[] {"bookingId", "amountPaise", "slabPercent", "feePaise", "policyId",
                    "trigger"}) {
                assertThat(again.path(field)).as(field).isEqualTo(first.path(field));
            }
            assertThat(h.status(id)).isEqualTo(released ? "CANCELLED" : "CANCELLATION_PENDING");
            assertThat(h.count(id, "CancellationDecided")).isEqualTo(1);
        }
    }

    @Test
    void aLostBookingCompensatingIsIssuedAgainWhilePaymentHasNoRefund() throws Exception {
        UUID settled = compensating("hold-ro-comp-settled");
        settledRecord(settled);
        UUID inFlight = compensating("hold-ro-comp-flight");
        h.payment.report(inFlight, "UNKNOWN", h.amount(inFlight));

        sweep(settled);
        sweep(inFlight);

        for (UUID id : new UUID[] {settled, inFlight}) {
            List<JsonNode> requests = sent(id, "BookingCompensating");
            assertThat(requests).hasSize(2);
            assertThat(requests.get(1).path("eventId").asText()).isNotEqualTo(requests.get(0).path("eventId").asText());
            JsonNode again = requests.get(1).path("payload");
            assertThat(again.path("reissue").asBoolean()).isTrue();
            assertThat(again.path("amountPaise").asLong()).isEqualTo(h.amount(id));
            assertThat(again.path("currency").asText()).isEqualTo("INR");
            assertThat(again.path("reason").asText()).isEqualTo("SEATS_EXPIRED");
            assertThat(h.status(id)).isEqualTo("COMPENSATING");
        }
    }

    @Test
    void aRefundPaymentAlreadyHasIsAppliedAndNotAskedForAgain() throws Exception {
        UUID pending = compensating("hold-ro-has-pending");
        refund(settledRecord(pending), "PENDING", h.amount(pending));
        UUID done = compensating("hold-ro-has-settled");
        refund(settledRecord(done), "SETTLED", h.amount(done));
        UUID escalated = compensating("hold-ro-has-escalated");
        refund(settledRecord(escalated), "FAILED_ESCALATED", h.amount(escalated));
        double alerts = h.alerts("refund_escalated");

        sweep(pending);
        sweep(done);
        sweep(escalated);

        assertThat(h.status(pending)).isEqualTo("REFUND_PENDING");
        assertThat(h.booking(pending)).containsEntry("refund_status", "PENDING");
        assertThat(h.status(done)).isEqualTo("REFUNDED");
        assertThat(h.payload(done, "BookingRefunded").path("refundedPaise").asLong()).isEqualTo(h.amount(done));
        assertThat(h.status(escalated)).isEqualTo("COMPENSATING");
        assertThat(h.booking(escalated)).containsEntry("refund_status", "FAILED_ESCALATED");
        assertThat(h.alerts("refund_escalated")).isEqualTo(alerts + 1);
        for (UUID id : new UUID[] {pending, done, escalated}) {
            assertThat(h.count(id, "BookingCompensating")).isEqualTo(1);
        }
        // RefundSettled lost while REFUND_PENDING
        refund(settledRecord(pending), "SETTLED", h.amount(pending));
        sweep(pending);
        assertThat(h.status(pending)).isEqualTo("REFUNDED");
        long reads = h.payment.reads(pending);
        sweep(pending);
        assertThat(h.payment.reads(pending)).isEqualTo(reads);
    }

    @Test
    void aCancellationsRefundIsMirroredUntilItIsSettled() throws Exception {
        UUID id = cancelled("hold-ro-mirror", true);
        refund(settledRecord(id), "UNKNOWN", 45000);
        sweep(id);
        assertThat(h.booking(id)).containsEntry("refund_status", "UNKNOWN").containsEntry("status", "CANCELLED");

        refund(settledRecord(id), "SETTLED", 45000);
        sweep(id);
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED").containsEntry("status", "CANCELLED");
        assertThat(h.count(id, "RefundRequested")).isEqualTo(1);
        long reads = h.payment.reads(id);
        sweep(id);
        assertThat(h.payment.reads(id)).isEqualTo(reads);
    }

    @Test
    void aLostPaymentFailedWhileCompensating() throws Exception {
        UUID failed = compensating("hold-ro-failed");
        h.payment.report(failed, "FAILED", h.amount(failed)).put("failureCode", "BOOKING_CLOSED");
        // Payment never made a payment: only its NO_PAYMENT answer can end this, so the question is asked again
        UUID absent = compensating("hold-ro-absent");
        h.payment.forget(absent);

        sweep(failed);
        sweep(absent);

        assertThat(h.status(failed)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.booking(failed)).containsEntry("status_reason", "BOOKING_CLOSED").containsEntry("card_token", null);
        assertThat(h.count(failed, "BookingFailed")).isEqualTo(1);
        assertThat(h.count(failed, "BookingCompensating")).isEqualTo(1);
        assertThat(h.status(absent)).isEqualTo("COMPENSATING");
        assertThat(h.count(absent, "BookingCompensating")).isEqualTo(2);

        h.deliver(Events.failed(absent, UUID.randomUUID(), "NO_PAYMENT"));
        assertThat(h.status(absent)).isEqualTo("FAILED_PAYMENT");
        long reads = h.payment.reads(absent);
        sweep(absent);
        assertThat(h.payment.reads(absent)).isEqualTo(reads);
    }

    @Test
    void refundEventsIgnoredWhileWaitingForThePaymentAreAppliedLater() throws Exception {
        for (String waiting : new String[] {"AWAITING_PAYMENT", "PAYMENT_UNKNOWN"}) {
            h.voidAllTickets();
            UUID id = h.paying("hold-ro-early-" + waiting, "A1", "A2");
            if (waiting.equals("PAYMENT_UNKNOWN")) {
                h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));
            }
            h.deliver(Events.refund("RefundCreated", id, h.paymentId(id), 100));
            h.deliver(Events.refundSettled(id, h.paymentId(id), 100));
            assertThat(h.status(id)).isEqualTo(waiting);
            h.deliver(Events.mismatched(id, h.paymentId(id), h.amount(id), 100, "INR"));
            assertThat(h.status(id)).isEqualTo("COMPENSATING");
            ObjectNode report = h.payment.report(id, "CAPTURED", h.amount(id)).put("escalationReason", "MISMATCH")
                    .put("postedPaise", 100).put("postedCurrency", "INR");
            refund(report, "SETTLED", 100);

            sweep(id);

            assertThat(h.status(id)).isEqualTo("REFUNDED");
            assertThat(h.payload(id, "BookingRefunded").path("refundedPaise").asLong()).isEqualTo(100);
            assertThat(h.count(id, "BookingCompensating")).isEqualTo(1);
        }
    }

    @Test
    void aFailedRecordForASettledBookingNeverEndsItAndIsAlerted() throws Exception {
        UUID id = compensating("hold-ro-contradiction");
        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false)); // recorded: money moved
        h.payment.report(id, "FAILED", h.amount(id)).put("failureCode", "CARD_DECLINED");
        double alerts = h.alerts("refund_owed_but_payment_failed");

        sweep(id);

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.events(id)).doesNotContain("BookingFailed");
        assertThat(h.alerts("refund_owed_but_payment_failed")).isEqualTo(alerts + 1);
    }

    @Test
    void aCancelledBookingPaymentCannotRefundIsAlertedNotAsked() throws Exception {
        UUID id = cancelled("hold-ro-nopayment", true);
        h.payment.forget(id);
        double alerts = h.alerts("refund_without_settled_payment");

        sweep(id);

        assertThat(h.count(id, "RefundRequested")).isEqualTo(1);
        assertThat(h.alerts("refund_without_settled_payment")).isEqualTo(alerts + 1);
    }

    @Test
    void noAnswerIsNeverNoRefund() throws Exception {
        UUID comp = compensating("hold-ro-down-comp");
        UUID cancel = cancelled("hold-ro-down-cancel", true);
        h.payment.stop();
        try {
            sweep(comp);
            sweep(cancel);
        } finally {
            h.payment.restart();
        }
        assertThat(h.count(comp, "BookingCompensating")).isEqualTo(1);
        assertThat(h.count(cancel, "RefundRequested")).isEqualTo(1);
        assertThat(h.status(comp)).isEqualTo("COMPENSATING");
        assertThat(h.jdbc.queryForObject("SELECT failures FROM sweep_state WHERE booking_id = ? "
                + "AND sweep = 'REFUND_OBLIGATION'", Integer.class, comp)).isEqualTo(1);
    }

    @Test
    void sixtySecondsUntouchedThenBackingOffToFiveMinutes() throws Exception {
        UUID id = compensating("hold-ro-backoff");
        settledRecord(id);
        h.jdbc.update("DELETE FROM sweep_state WHERE booking_id = ?", id);
        age(id, "50 seconds");
        h.refunds().tick();
        assertThat(h.payment.reads(id)).isZero();

        age(id, "61 seconds");
        h.refunds().tick();
        h.refunds().tick();
        assertThat(h.payment.reads(id)).isEqualTo(1);
        assertThat(secondsUntilNextLook(id)).isBetween(59L, 63L);

        age(id, "3 minutes");
        lookAgain(id);
        assertThat(secondsUntilNextLook(id)).isBetween(178L, 182L);

        age(id, "2 hours");
        lookAgain(id);
        assertThat(secondsUntilNextLook(id)).isBetween(298L, 301L);
        assertThat(h.count(id, "BookingCompensating")).isEqualTo(4);
    }

    @Test
    void twoReplicasAskOnce() throws Exception {
        UUID id = compensating("hold-ro-replicas");
        settledRecord(id);
        age(id, "61 seconds");
        h.jdbc.update("DELETE FROM sweep_state WHERE booking_id = ?", id);

        Sweeps.together(List.of(() -> h.refunds().tick(), () -> h.refunds().tick()));

        assertThat(h.count(id, "BookingCompensating")).isEqualTo(2);
        assertThat(h.payment.reads(id)).isEqualTo(1);
    }
}
