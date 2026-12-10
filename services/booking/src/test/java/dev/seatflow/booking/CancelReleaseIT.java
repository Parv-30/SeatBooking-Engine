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

/** RFC 0002 F41: a release that keeps failing is retried and alerted; the refund proceeds regardless. */
@Testcontainers
class CancelReleaseIT {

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
        assertThat(h.cancel(CheckoutHarness.USER, id, UUID.randomUUID().toString(), 45000).status()).isEqualTo(202);
        return id;
    }

    private static void attempt(UUID id) {
        h.makeDue(id);
        h.runner().runNow(id, CheckoutHarness.shortWait());
    }

    @Test
    void alertsWhilePending() throws Exception {
        UUID id = decided("hold-cl-pending");
        h.seat.queueRelease("status:503", "status:503", "status:503");
        double alerts = h.alerts("release_pending_over_60s");

        attempt(id);
        assertThat(h.alerts("release_pending_over_60s")).isEqualTo(alerts);
        h.jdbc.update("UPDATE booking SET updated_at = now() - interval '61 seconds' WHERE booking_id = ?", id);
        // the refund does not wait for the release
        h.deliver(Events.refundSettled(id, h.paymentId(id), 45000));
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED");
        attempt(id);
        assertThat(h.alerts("release_pending_over_60s")).isEqualTo(alerts + 1);
        attempt(id);
        assertThat(h.alerts("release_pending_over_60s")).isEqualTo(alerts + 2);
        assertThat(h.status(id)).isEqualTo("CANCELLATION_PENDING");
        assertThat(h.events(id)).doesNotContain("BookingCancelled");
        assertThat(h.saga(id)).containsEntry("status", "ACTIVE").containsEntry("retry_count", 3);

        attempt(id);

        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED");
        assertThat(h.count(id, "BookingCancelled")).isEqualTo(1);
    }

    @Test
    void aStaleOwnershipAnswerIsNeverACancellation() throws Exception {
        UUID id = decided("hold-cl-stale");
        h.seat.queueRelease("release-stale");

        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("CANCELLATION_PENDING");
        assertThat(h.saga(id)).containsEntry("status", "STUCK").containsEntry("last_error_code", "STALE_OWNERSHIP");
        assertThat(h.events(id)).doesNotContain("BookingCancelled");
    }
}
