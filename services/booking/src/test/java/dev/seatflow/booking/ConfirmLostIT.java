package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F18: {@code RESERVATION_LOST} is B15, then the refund runs its course (B20, B22). */
@Testcontainers
class ConfirmLostIT {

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
    void freeTheSeats() {
        h.voidAllTickets();
        h.seat.reservedUntilIn(Duration.ofMinutes(10));
    }

    @Test
    void aLostReservationCompensatesAndIsRefunded() throws Exception {
        UUID id = h.confirming("hold-lost", "A1", "A2");
        h.seat.queueConfirm("confirm-lost");

        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id)).containsEntry("status_reason", "RESERVATION_LOST");
        assertThat(h.tickets(id)).isZero();
        assertThat(h.saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "DONE");
        assertThat(h.events(id)).doesNotContain("PaymentResolved"); // it was never flagged
        assertThat(h.payload(id, "BookingCompensating").path("reason").asText()).isEqualTo("RESERVATION_LOST");
        assertThat(h.payload(id, "BookingCompensating").path("amountPaise").asLong()).isEqualTo(h.amount(id));

        UUID paymentId = h.paymentId(id);
        h.deliver(Events.failed(id, paymentId, "CARD_DECLINED")); // the money was taken: not B21
        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        h.deliver(Events.refund("RefundCreated", id, paymentId, h.amount(id)));
        assertThat(h.status(id)).isEqualTo("REFUND_PENDING");
        assertThat(h.booking(id)).containsEntry("refund_status", "REQUESTED");
        h.deliver(Events.refundSettled(id, paymentId, h.amount(id)));
        assertThat(h.status(id)).isEqualTo("REFUNDED");
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED");
        assertThat(h.payload(id, "BookingRefunded").path("refundedPaise").asLong()).isEqualTo(h.amount(id));
    }

    /** Settled close to the end of the reservation: flagged at B6, and the flag is given up when the seats are lost. */
    @Test
    void aFlaggedBookingGivesUpTheFlagWhenTheReservationIsLost() throws Exception {
        h.seat.reservedUntilIn(Duration.ofSeconds(100)); // pay-margin 60 s leaves time to pay
        UUID id = h.paying("hold-lost-flagged", "A1", "A2");
        h.jdbc.update("UPDATE booking SET reserved_until = now() + interval '30 seconds' WHERE booking_id = ?", id);

        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false));

        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.booking(id).get("seat_flagged_at")).isNotNull();
        assertThat(h.events(id)).contains("PaymentUnknown");

        h.seat.expire(id);
        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.payload(id, "PaymentResolved").path("resolution").asText()).isEqualTo("ABANDONED");
        assertThat(h.events(id)).containsSubsequence("PaymentUnknown", "PaymentResolved", "BookingCompensating");
    }

    /** The seat flag rule (b): never cleared while a confirm is pending, and B14 sends no PaymentResolved. */
    @Test
    void aFlaggedBookingThatConfirmsSendsNoPaymentResolved() throws Exception {
        UUID id = h.paying("hold-flag-ok", "A1", "A2");
        h.jdbc.update("UPDATE booking SET reserved_until = now() + interval '30 seconds' WHERE booking_id = ?", id);
        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false));

        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(h.events(id)).containsSubsequence("PaymentUnknown", "BookingConfirmed")
                .doesNotContain("PaymentResolved");
    }
}
