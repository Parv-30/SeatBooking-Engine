package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 X1, X2: a crash between the saga's steps is picked up by the sweep from the persisted state. */
@Testcontainers
class CheckoutCrashIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;
    private static final Duration BUDGET = Duration.ofSeconds(3);

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES);
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    /** X1: the process died right after B1 committed, before any reserve. */
    @Test
    void afterCreate() throws Exception {
        UUID id = h.create("hold-x1", "A1", "A2");
        assertThat(h.status(id)).isEqualTo("PENDING");
        assertThat(h.saga(id)).containsEntry("status", "ACTIVE").containsEntry("step", "RESERVE_SEATS");
        assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString())))
                .isEmpty();

        h.sweepUntilQuiet(3); // the restarted service's sweep

        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.versions(id)).containsOnlyKeys("A1", "A2");
        assertThat(h.seat.rows(id)).isEqualTo(h.versions(id));
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingAwaitingPayment");
        assertThat(h.saga(id)).containsEntry("status", "DONE");
        assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString())))
                .hasSize(1);
    }

    /** The process died after B2 committed (status RESERVING_SEATS) while it held the lease. */
    @Test
    void afterTheReserveStartedAndTheLeaseHolderDied() throws Exception {
        UUID id = h.create("hold-b2", "A1");
        h.jdbc.update("UPDATE booking SET status = 'RESERVING_SEATS', version = version + 1 WHERE booking_id = ?", id);
        h.jdbc.update("UPDATE saga_state SET lease_owner = 'dead-worker', "
                + "lease_expires_at = now() + interval '30 seconds' WHERE booking_id = ?", id);

        h.sweep().tick(); // the dead worker's lease has not expired yet
        assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString())))
                .isEmpty();

        h.jdbc.update("UPDATE saga_state SET lease_expires_at = now() - interval '1 second' WHERE booking_id = ?", id);
        h.sweepUntilQuiet(3);

        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString())))
                .hasSize(1);
    }

    /** X2: Seat committed the rows, the reply never arrived (and the process may have died): replay by bookingId. */
    @Test
    void seatCommittedNoReply() throws Exception {
        UUID id = h.create("hold-x2", "A1", "A2");
        h.seat.commitButDropNextReserveReply();

        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).as("Booking does not know; it must not compensate").isEqualTo("RESERVING_SEATS");
        assertThat(h.versions(id)).isEmpty();
        Map<String, Long> committed = h.seat.rows(id);
        assertThat(committed).hasSize(2);

        h.makeDue(id);
        h.sweepUntilQuiet(3);

        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.versions(id)).as("the replay returns what was committed").isEqualTo(committed);
        var mine = h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString())).toList();
        assertThat(mine).hasSize(2);
        assertThat(mine.get(1).body()).isEqualTo(mine.get(0).body());
        assertThat(h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString()))).isEmpty();
    }
}
