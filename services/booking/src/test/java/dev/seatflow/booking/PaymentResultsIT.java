package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.platform.inbox.ImpossibleEventException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The effects of each payment and seat event (RFC 0002 5.1), through the real consumers. */
@Testcontainers
class PaymentResultsIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES);
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @BeforeEach
    void clean() {
        h.voidAllTickets();
    }

    private long inboxRows() {
        return h.jdbc.queryForObject("SELECT count(*) FROM processed_event", Long.class);
    }

    private Map<String, Object> snapshot(UUID id) {
        return h.booking(id);
    }

    /** The card token is still there when Booking never learned that Payment accepted (the step crashed). */
    private UUID unrecordedPayment(String hold) throws Exception {
        UUID id = h.awaitingPayment(hold, "A1", "A2");
        assertThat(h.pay(CheckoutHarness.USER, id, "tok_0123456789abcdef").status()).isEqualTo(202);
        assertThat(h.booking(id)).containsEntry("card_token", "tok_0123456789abcdef").containsEntry("payment_id", null);
        return id;
    }

    @Test
    void b6SetsThePaymentIdDropsTheTokenAndSchedulesTheConfirm() throws Exception {
        UUID id = unrecordedPayment("hold-b6");
        UUID paymentId = UUID.randomUUID();

        h.deliver(Events.settled(id, paymentId, h.amount(id), false));

        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.booking(id)).containsEntry("payment_id", paymentId).containsEntry("card_token", null)
                .containsEntry("seat_flagged_at", null);
        assertThat(h.saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "ACTIVE");
        assertThat(h.events(id)).doesNotContain("PaymentUnknown");
    }

    @Test
    void b7FromPaymentFailedDropsTheTokenAndReleases() throws Exception {
        UUID id = unrecordedPayment("hold-b7");

        h.deliver(Events.failed(id, UUID.randomUUID(), "CARD_DECLINED"));

        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("status_reason", "CARD_DECLINED");
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("release_reason", "PAYMENT_FAILED");
    }

    @Test
    void b8FlagsOnceAndAFailureAfterItResolvesTheFlag() throws Exception {
        UUID id = h.paying("hold-b8", "A1", "A2");

        h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));
        h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));

        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(h.booking(id).get("seat_flagged_at")).isNotNull();
        assertThat(h.events(id).stream().filter("PaymentUnknown"::equals)).hasSize(1);

        h.deliver(Events.failed(id, h.paymentId(id), "CARD_DECLINED"));

        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.payload(id, "PaymentResolved").path("resolution").asText()).isEqualTo("FAILED");
    }

    @Test
    void b16ForAWrongAmountAWrongCurrencyAForcedRefundAndAMismatchNeverConfirms() throws Exception {
        List<String> cases = List.of("amount", "forced", "mismatch-currency", "mismatch-amount");
        for (String name : cases) {
            UUID id = unrecordedPayment("hold-b16-" + name);
            UUID paymentId = UUID.randomUUID();
            long amount = h.amount(id);

            h.deliver(switch (name) {
                case "amount" -> Events.settled(id, paymentId, amount + 1, false);
                case "forced" -> Events.settled(id, paymentId, amount, true);
                case "mismatch-currency" -> Events.mismatched(id, paymentId, amount, amount, "USD");
                default -> Events.mismatched(id, paymentId, amount, 1, "INR");
            });

            assertThat(h.status(id)).as(name).isEqualTo("COMPENSATING");
            assertThat(h.booking(id)).as(name).containsEntry("card_token", null).containsEntry("payment_id", paymentId)
                    .containsEntry("status_reason", "PAYMENT_MISMATCH");
            assertThat(h.booking(id).get("payment_settled_at")).as(name).isNotNull();
            assertThat(h.saga(id)).as(name).containsEntry("step", "RELEASE_SEATS");
            assertThat(h.events(id)).as(name).contains("BookingCompensating");
        }
    }

    /** Invariant 2: only the booking's own payment may settle it. */
    @Test
    void aSettlementOfAnotherPaymentIsImpossibleAndChangesNothing() throws Exception {
        UUID id = h.paying("hold-other-payment", "A1", "A2");
        Map<String, Object> before = snapshot(id);
        long inbox = inboxRows();

        assertThatThrownBy(() -> h.deliver(Events.settled(id, UUID.randomUUID(), h.amount(id), false)))
                .isInstanceOf(ImpossibleEventException.class);

        assertThat(snapshot(id)).isEqualTo(before);
        assertThat(inboxRows()).as("the inbox row rolled back with it").isEqualTo(inbox);
    }

    @Test
    void seatsConfirmedForOtherVersionsOrBeforeAnySettlementIsImpossible() throws Exception {
        UUID id = h.confirming("hold-versions", "A1", "A2");
        Map<String, Long> other = new TreeMap<>(h.versions(id));
        other.replaceAll((seat, v) -> v + 1);

        assertThatThrownBy(() -> h.deliver(Events.seatsConfirmed(id, other))).isInstanceOf(ImpossibleEventException.class);
        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.tickets(id)).isZero();

        UUID unpaid = h.paying("hold-confirmed-unpaid", "B1", "B2");
        assertThatThrownBy(() -> h.deliver(Events.seatsConfirmed(unpaid, h.versions(unpaid))))
                .isInstanceOf(ImpossibleEventException.class);
        assertThat(h.status(unpaid)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.tickets(unpaid)).isZero();
    }

    @Test
    void anEventForAnUnknownBookingIsImpossible() {
        UUID unknown = UUID.randomUUID();
        assertThatThrownBy(() -> h.deliver(Events.settled(unknown, UUID.randomUUID(), 100, false)))
                .isInstanceOf(ImpossibleEventException.class);
        assertThatThrownBy(() -> h.deliver(Events.seatsExpired(unknown, Map.of("A1", 1L))))
                .isInstanceOf(ImpossibleEventException.class);
    }

    /** Carried item (j): other types on the topics are acknowledged and ignored, never dead-lettered. */
    @Test
    void unknownEventTypesAreIgnored() throws Exception {
        UUID id = h.paying("hold-unknown-types", "A1", "A2");
        Map<String, Object> before = snapshot(id);
        long inbox = inboxRows();
        UUID paymentId = h.paymentId(id);
        var voidRetried = Events.object().put("paymentId", paymentId.toString()).put("bookingId", id.toString())
                .put("mode", "VOID").put("reasonCode", "MANUAL");
        List<ConsumerRecord<String, byte[]>> records = List.of(
                Events.record("payment.events", UUID.randomUUID(), "PaymentVoidRetried", paymentId.toString(), voidRetried),
                Events.record("payment.events", UUID.randomUUID(), "SomethingNew", paymentId.toString(), Events.object()),
                Events.record("seat.events", UUID.randomUUID(), "SeatsReserved", "show-1", Events.object()));

        records.forEach(h::deliver);

        assertThat(snapshot(id)).isEqualTo(before);
        assertThat(inboxRows()).isEqualTo(inbox);
    }

    @Test
    void seatsExpiredWhileReservingFailsTheBookingForWantOfSeats() throws Exception {
        UUID id = h.create("hold-b4-expired", "A1", "A2");
        h.jdbc.update("UPDATE booking SET status = 'RESERVING_SEATS' WHERE booking_id = ?", id);

        h.deliver(Events.seatsExpired(id, Map.of("A1", 7L, "A2", 8L)));
        h.sweepUntilQuiet(3);

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.payload(id, "BookingFailed").path("reason").asText()).isEqualTo("SEATS_EXPIRED");
        assertThat(h.seat.reserveCalls()).noneMatch(c -> c.body().path("bookingId").asText().equals(id.toString()));
    }

    /** Carried item (j): a cancellation completes on the release alone; a 0% refund never produces a refund event. */
    @Test
    void aCancellationWithNothingToRefundCompletesOnTheReleaseAlone() throws Exception {
        UUID id = h.confirming("hold-zero-refund", "A1", "A2");
        h.runner().runNow(id, CheckoutHarness.shortWait());
        h.jdbc.update("UPDATE booking SET status = 'CANCELLATION_PENDING', version = version + 1, "
                + "cancellation = '{\"refundPaise\":0,\"feePaise\":50000}'::jsonb WHERE booking_id = ?", id);
        var released = Events.seatsReleased(id, h.versions(id), "CANCELLED");

        h.deliver(released);
        h.deliver(released);

        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.booking(id)).containsEntry("refund_status", null);
        assertThat(h.events(id).stream().filter("BookingCancelled"::equals)).hasSize(1);
    }

    @Test
    void refundEventsOnlyMirrorAndNeverMoveBackFromSettled() throws Exception {
        UUID id = h.paying("hold-mirror", "A1", "A2");
        UUID paymentId = h.paymentId(id);
        var versions = h.versions(id);
        h.seat.expire(id);
        h.deliver(Events.seatsExpired(id, versions));
        double alerts = h.alerts("refund_escalated");

        h.deliver(Events.refundRejected(id, paymentId, 100));
        assertThat(h.status(id)).as("a rejected refund leaves the booking compensating").isEqualTo("COMPENSATING");
        assertThat(h.booking(id)).containsEntry("refund_status", "FAILED_ESCALATED");
        h.deliver(Events.refund("RefundRetried", id, paymentId, 100));
        assertThat(h.booking(id)).containsEntry("refund_status", "PENDING");
        h.deliver(Events.refund("RefundUnknown", id, paymentId, 100));
        assertThat(h.booking(id)).containsEntry("refund_status", "UNKNOWN");
        h.deliver(Events.refundEscalated(id, paymentId));
        assertThat(h.alerts("refund_escalated")).isEqualTo(alerts + 2);

        h.deliver(Events.refund("RefundCreated", id, paymentId, 100));
        h.deliver(Events.refundSettled(id, paymentId, 100));
        h.deliver(Events.refundEscalated(id, paymentId));

        assertThat(h.status(id)).isEqualTo("REFUNDED");
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED");
    }

    /** Carried item (c): a definitive rejection of a create that was in flight when compensation began is B21. */
    @Test
    void aPaymentRejectedWhileCompensatingTakesB21() throws Exception {
        UUID id = unrecordedPayment("hold-b21-create");
        h.payment.queueCreate("409:BOOKING_CLOSED");
        var versions = h.versions(id);
        // the booking is compensating by the time Payment is asked: the step is replaced while its call is in flight
        h.payment.beforeNextCreateAnswer(() -> h.deliver(Events.seatsExpired(id, versions)));

        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.booking(id)).containsEntry("card_token", null);
        assertThat(h.events(id)).containsSubsequence("BookingCompensating", "BookingFailed");
        // the same inline run goes on to the release B12 scheduled: the rejected create must not have closed it
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("status", "DONE");
        assertThat(h.seat.releaseCalls()).filteredOn(c -> c.path().endsWith(id.toString())).hasSize(1);
        assertThat(h.seat.rows(id)).isEmpty();
    }
}
