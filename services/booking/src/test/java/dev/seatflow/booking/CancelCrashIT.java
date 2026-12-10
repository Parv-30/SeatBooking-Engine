package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 X14 and X15: a crash on either side of the release still ends in one cancelled booking. */
@Testcontainers
class CancelCrashIT {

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
        h.jdbc.update("UPDATE saga_state SET status = 'DONE'");
        h.voidAllTickets();
    }

    private static UUID decided(String hold) throws Exception {
        UUID id = h.confirmed(hold, "A1", "A2");
        // the inline run is off: the process "died" right after the decision committed
        assertThat(h.cancel(CheckoutHarness.USER, id, UUID.randomUUID().toString(), 45000).status()).isEqualTo(202);
        assertThat(h.status(id)).isEqualTo("CANCELLATION_PENDING");
        assertThat(h.count(id, "RefundRequested")).isEqualTo(1);
        return id;
    }

    private static long releases(UUID id) {
        return h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString())).count();
    }

    private static void assertCancelledOnce(UUID id) {
        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.count(id, "BookingCancelled")).isEqualTo(1);
        assertThat(h.count(id, "RefundRequested")).isEqualTo(1);
        assertThat(h.seat.rows(id)).isEmpty();
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("status", "DONE");
    }

    @Test
    void beforeRelease() throws Exception {
        UUID id = decided("hold-cc-before");
        assertThat(releases(id)).isZero();

        h.sweepUntilQuiet(3);

        assertThat(releases(id)).isEqualTo(1);
        assertCancelledOnce(id);
    }

    @Test
    void afterRelease() throws Exception {
        UUID id = decided("hold-cc-after");
        h.seat.commitButDropNextReleaseReply();
        h.runner().runNow(id, CheckoutHarness.shortWait());
        assertThat(h.status(id)).isEqualTo("CANCELLATION_PENDING");
        assertThat(h.seat.rows(id)).isEmpty();

        h.makeDue(id);
        h.sweepUntilQuiet(3);

        assertThat(releases(id)).isEqualTo(2);
        assertCancelledOnce(id);
    }

    @Test
    void theSeatsReleasedEventAloneCancelsAndTheStepStillFinishes() throws Exception {
        UUID id = decided("hold-cc-event");
        h.deliver(Events.seatsReleased(id, h.versions(id), "CANCELLED"));
        assertThat(h.status(id)).isEqualTo("CANCELLED");

        h.sweepUntilQuiet(3);

        assertCancelledOnce(id);
    }
}
