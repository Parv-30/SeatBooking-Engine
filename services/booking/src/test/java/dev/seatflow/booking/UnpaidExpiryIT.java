package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.app.BookingTransitions;
import dev.seatflow.booking.app.TriggerData;
import dev.seatflow.booking.domain.Sweep;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.SweepStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Sweeps;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The two deadlines before any money is involved: unpaid expiry (B9) and the reserve deadline (B4). */
@Testcontainers
class UnpaidExpiryIT {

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

    @Test
    void anUnpaidBookingExpiresAfterTheGrace() throws Exception {
        UUID id = h.awaitingPayment("hold-unpaid", "A1", "A2");
        Sweeps.atOneInstant(h, () -> {
            h.reservedUntilIn(id, "-30 seconds");
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
            h.reservedUntilIn(id, "-30.001 seconds");
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("EXPIRED");
        });
        h.reservedUntilIn(id, "-20 seconds");
        h.deadlines().tick();
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        h.jdbc.update("UPDATE booking SET card_token = 'tok_notyetcleared' WHERE booking_id = ?", id);

        h.reservedUntilIn(id, "-31 seconds");
        h.deadlines().tick();
        h.deadlines().tick();

        assertThat(h.status(id)).isEqualTo("EXPIRED");
        assertThat(h.booking(id)).containsEntry("status_reason", "UNPAID_EXPIRY").containsEntry("card_token", null);
        assertThat(h.count(id, "BookingExpired")).isEqualTo(1);
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("release_reason", "UNPAID_EXPIRY");
        h.sweepUntilQuiet(3);
        assertThat(h.seat.rows(id)).isEmpty();
    }

    /**
     * The sweep claimed the booking as unpaid, and a pay committed before the claim was acted on: the recheck under the
     * row lock keeps it from expiring. (The pay is let in by moving the reservation, then the reservation is moved back.)
     */
    @Test
    void aPayBetweenTheClaimAndTheExpiryWins() throws Exception {
        UUID id = h.awaitingPayment("hold-claim-pay", "A1", "A2");
        h.reservedUntilIn(id, "-31 seconds");
        assertThat(h.app.getBean(SweepStore.class)
                .claim(Sweep.UNPAID_EXPIRY, Duration.ofSeconds(30), Duration.ofSeconds(30), 100))
                .extracting(SweepStore.Due::bookingId).contains(id);

        h.jdbc.update("UPDATE booking SET pay_by = now() + interval '5 minutes' WHERE booking_id = ?", id);
        assertThat(h.pay(CheckoutHarness.USER, id, "tok_0123456789abcdef").status()).isEqualTo(202);
        h.app.getBean(BookingTransitions.class).apply(id, Trigger.UNPAID_EXPIRY, TriggerData.NONE);

        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.booking(id).get("payment_requested_at")).isNotNull();
        assertThat(h.events(id)).doesNotContain("BookingExpired");
    }

    /** B4 is due at the deadline itself. */
    @Test
    void theReserveDeadlineIsExact() throws Exception {
        UUID id = h.create("hold-reserve-exact", "A1", "A2");

        Sweeps.atOneInstant(h, () -> {
            h.jdbc.update("UPDATE booking SET reserve_deadline = now() + interval '1 millisecond' "
                    + "WHERE booking_id = ?", id);
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("PENDING");
            h.jdbc.update("UPDATE booking SET reserve_deadline = now() WHERE booking_id = ?", id);
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        });
    }

    @Test
    void aBookingWithAPaymentRequestedNeverExpiresAsUnpaid() throws Exception {
        UUID id = h.paying("hold-requested", "A1", "A2");
        h.reservedUntilIn(id, "-5 minutes");

        h.deadlines().tick();

        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN"); // B8, the flag lead, is what applies
        assertThat(h.events(id)).doesNotContain("BookingExpired");
    }

    @Test
    void aReserveStillRunningAtItsDeadlineFailsTheBooking() throws Exception {
        UUID id = h.create("hold-reserving", "A1", "A2");
        h.seat.queueReserve("status:503");
        h.runner().runNow(id, CheckoutHarness.shortWait());
        assertThat(h.status(id)).isEqualTo("RESERVING_SEATS");
        h.deadlines().tick();
        assertThat(h.status(id)).as("before the deadline").isEqualTo("RESERVING_SEATS");

        h.jdbc.update("UPDATE booking SET reserve_deadline = now() WHERE booking_id = ?", id);
        h.deadlines().tick();

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.booking(id)).containsEntry("status_reason", "RESERVE_DEADLINE");
        assertThat(h.payload(id, "BookingFailed").path("reason").asText()).isEqualTo("RESERVE_DEADLINE");
    }

    @Test
    void aReserveThatNeverStartedTakesB2AndB4() throws Exception {
        UUID id = h.create("hold-pending", "A1", "A2");
        assertThat(h.status(id)).isEqualTo("PENDING");
        h.jdbc.update("UPDATE booking SET reserve_deadline = now() - interval '1 second' WHERE booking_id = ?", id);
        int reserves = h.seat.reserveCalls().size();

        h.deadlines().tick();
        h.makeDue(id);
        h.sweepUntilQuiet(3); // the left-over reserve step only finishes

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingFailed");
        assertThat(h.seat.reserveCalls()).hasSize(reserves);
        assertThat(h.saga(id)).containsEntry("status", "DONE");
    }
}
