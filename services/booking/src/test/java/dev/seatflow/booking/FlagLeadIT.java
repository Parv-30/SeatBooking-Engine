package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * RFC 0002 B8 and the seat flag rule by the deadline sweep, F15, and what the sweep does when a booking keeps failing
 * or several replicas run it. The real-Seat half of F14 ({@code sweeperDoesNotExpireInFlight}) is an e2e test.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class FlagLeadIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        // a batch of one, so a booking that keeps failing would be in the way of the next if it were not backed off
        h = CheckoutHarness.start(POSTGRES, "--booking.sweep.batch=1", "--booking.sweep.budget=60s");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @Test
    void theFlagIsDueExactlyFortyFiveSecondsBeforeTheReservationEnds() throws Exception {
        UUID id = h.paying("hold-boundary", "A1", "A2");

        Sweeps.atOneInstant(h, () -> {
            h.reservedUntilIn(id, "45.001 seconds");
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
            h.reservedUntilIn(id, "45 seconds");
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
        });

        h.reservedUntilIn(id, "30 seconds");
        h.deadlines().tick();
        h.deadlines().tick();

        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(h.booking(id).get("seat_flagged_at")).isNotNull();
        assertThat(h.count(id, "PaymentUnknown")).isEqualTo(1);
    }

    @Test
    void aBookingNobodyAskedToPayIsNotFlagged() throws Exception {
        UUID id = h.awaitingPayment("hold-unrequested", "A1", "A2");
        h.reservedUntilIn(id, "10 seconds");

        h.deadlines().tick();

        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.booking(id)).containsEntry("seat_flagged_at", null);
    }

    @Test
    void aConfirmStillPendingNearTheEndKeepsItsSeatsOnce() throws Exception {
        UUID id = h.confirming("hold-confirming", "A1", "A2");
        assertThat(h.booking(id)).containsEntry("seat_flagged_at", null);
        h.reservedUntilIn(id, "30 seconds");

        h.deadlines().tick();
        h.deadlines().tick();

        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.booking(id).get("seat_flagged_at")).isNotNull();
        assertThat(h.count(id, "PaymentUnknown")).isEqualTo(1);
        assertThat(h.events(id)).doesNotContain("PaymentResolved");
    }

    /** F15: the flag did not reach Seat in time, the rows expired, and the money arrives: all of it goes back. */
    @Test
    void lateFlagRefunds() throws Exception {
        UUID id = h.paying("hold-late-flag", "B1", "B2");
        h.seat.expire(id); // Booking (or Kafka) was down while Seat's deadline passed
        h.reservedUntilIn(id, "-1 seconds");

        h.deadlines().tick();
        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false));
        h.sweepUntilQuiet(5);

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.payload(id, "PaymentResolved").path("resolution").asText()).isEqualTo("ABANDONED");
        assertThat(h.payload(id, "BookingCompensating").path("amountPaise").asLong()).isEqualTo(h.amount(id));
        assertThat(h.events(id)).doesNotContain("BookingConfirmed");
        assertThat(h.tickets(id)).isZero();
    }

    @Test
    void aBookingThatKeepsFailingIsBackedOffAndTheOthersGoOn(CapturedOutput output) throws Exception {
        UUID poisoned = h.paying("hold-poisoned", "A1", "A2");
        UUID healthy = h.paying("hold-healthy", "B1", "B2");
        h.reservedUntilIn(poisoned, "5 seconds"); // the longer waiting one: claimed first
        h.reservedUntilIn(healthy, "20 seconds");
        Sweeps.poison(POSTGRES, poisoned);

        h.deadlines().tick();

        assertThat(h.status(healthy)).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(h.status(poisoned)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.jdbc.queryForObject("SELECT failures FROM sweep_state WHERE booking_id = ? AND sweep = 'FLAG_LEAD'",
                Integer.class, poisoned)).isEqualTo(1);
        assertThat(h.jdbc.queryForObject("SELECT next_at > now() FROM sweep_state WHERE booking_id = ? "
                + "AND sweep = 'FLAG_LEAD'", Boolean.class, poisoned)).as("not retried at once").isTrue();

        String correlationId = h.jdbc.queryForObject("SELECT correlation_id FROM booking WHERE booking_id = ?",
                String.class, poisoned);
        assertThat(output.getAll().lines().filter(line -> line.contains("sweep failed for a booking")
                && line.contains(poisoned.toString())))
                .isNotEmpty()
                .allMatch(line -> line.contains("\"correlationId\":\"" + correlationId + "\""));

        double alerts = h.alerts("sweep_failing");
        for (int i = 0; i < 2; i++) {
            h.jdbc.update("UPDATE sweep_state SET next_at = now() WHERE booking_id = ?", poisoned);
            h.deadlines().tick();
        }
        assertThat(h.alerts("sweep_failing")).isGreaterThan(alerts);
        // out of the way of the other tests' ticks
        h.jdbc.update("UPDATE sweep_state SET next_at = now() + interval '1 hour' WHERE booking_id = ?", poisoned);
    }

    @Test
    void replicasSweepingAtOnceFlagEachBookingOnce() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            UUID id = h.paying("hold-replica-" + i, "A1", "A2");
            h.reservedUntilIn(id, "30 seconds");
            ids.add(id);
        }
        Callable<Object> tick = () -> h.deadlines().tick();

        Sweeps.together(List.of(tick, tick, tick, tick));
        h.deadlines().tick();

        for (UUID id : ids) {
            assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
            assertThat(h.count(id, "PaymentUnknown")).isEqualTo(1);
        }
    }
}
