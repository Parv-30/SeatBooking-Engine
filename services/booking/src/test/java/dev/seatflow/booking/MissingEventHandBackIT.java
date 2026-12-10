package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.time.OffsetDateTime;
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

/**
 * A slow Payment: one answer takes longer than a tick's budget, so every tick hands back the rest of its claim. What
 * was handed back keeps its place. The recheck is zero, so a booking just asked about is due again before the next
 * tick, as it is when a backlog makes a round through it longer than the real recheck.
 */
@Testcontainers
class MissingEventHandBackIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES, "--booking.sweep.budget=700ms", "--booking.missing-event.recheck=0s");
        h.payment.slowReads(800);
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @BeforeEach
    void park() {
        h.jdbc.update("UPDATE booking SET payment_requested_at = now() WHERE status = 'AWAITING_PAYMENT'");
        h.jdbc.update("DELETE FROM sweep_state");
    }

    /** Four waiting bookings, the longest waiting first. */
    private static List<UUID> waiting(String prefix) throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            UUID id = h.paying(prefix + i, "A1", "A2");
            h.requestedAgo(id, (10 - i) + " minutes");
            h.payment.report(id, "INITIATED", h.amount(id));
            ids.add(id);
        }
        return ids;
    }

    @Test
    void everyBookingIsAskedWithinABoundedNumberOfTicks() throws Exception {
        List<UUID> ids = waiting("hold-slow-");

        int ticks = 0;
        while (ticks < 6 && ids.stream().anyMatch(id -> h.payment.reads(id) == 0)) {
            h.missingEvents().tick();
            ticks++;
        }

        assertThat(ids).as("asked within %s ticks", ticks).allSatisfy(id -> assertThat(h.payment.reads(id)).isPositive());
    }

    @Test
    void aHandedBackClaimKeepsItsDueTimeAndItsFailureCount() throws Exception {
        List<UUID> ids = waiting("hold-handback-");
        UUID failedBefore = ids.get(3);
        h.jdbc.update("INSERT INTO sweep_state VALUES (?, 'MISSING_EVENT', 2, now() - interval '1 minute')",
                failedBefore);
        String nextAt = "SELECT next_at FROM sweep_state WHERE booking_id = ? AND sweep = 'MISSING_EVENT'";
        OffsetDateTime before = h.jdbc.queryForObject(nextAt, OffsetDateTime.class, failedBefore);

        h.missingEvents().tick();

        assertThat(h.payment.reads(ids.get(0))).isEqualTo(1);
        assertThat(h.payment.reads(ids.get(1))).as("not reached in this tick").isZero();
        assertThat(h.jdbc.queryForObject("SELECT s.next_at = b.payment_requested_at + interval '60 seconds' "
                + "FROM sweep_state s JOIN booking b USING (booking_id) "
                + "WHERE s.booking_id = ? AND s.sweep = 'MISSING_EVENT'", Boolean.class, ids.get(1))).isTrue();
        assertThat(h.jdbc.queryForObject(nextAt, OffsetDateTime.class, failedBefore)).isEqualTo(before);
        assertThat(h.jdbc.queryForObject("SELECT failures FROM sweep_state WHERE booking_id = ?", Integer.class,
                failedBefore)).isEqualTo(2);
    }
}
