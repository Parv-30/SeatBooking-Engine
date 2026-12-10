package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.domain.Sweep;
import dev.seatflow.booking.store.SweepStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The sweeps' claim: the order work is taken in, and that two sweepers never take the same booking. */
@Testcontainers
class SweepClaimIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static final Duration AFTER = Duration.ofSeconds(60);
    private static final Duration LEASE = Duration.ofSeconds(30);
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
    void park() {
        h.jdbc.update("UPDATE booking SET payment_requested_at = now() WHERE status = 'AWAITING_PAYMENT'");
        h.jdbc.update("DELETE FROM sweep_state");
        h.jdbc.update("UPDATE saga_state SET status = 'DONE'");
    }

    private static SweepStore sweeps() {
        return h.app.getBean(SweepStore.class);
    }

    private static List<UUID> claim(int limit) {
        return sweeps().claim(Sweep.MISSING_EVENT, AFTER, LEASE, limit).stream().map(SweepStore.Due::bookingId).toList();
    }

    private static List<UUID> waiting(String prefix, int count) throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID id = h.paying(prefix + i, "A1", "A2");
            h.requestedAgo(id, "5 minutes");
            ids.add(id);
        }
        return ids;
    }

    /**
     * More healthy due bookings than a batch, each due again as soon as it was looked at, and one that failed once and
     * is due: it is served after at most the bookings that were due before it.
     */
    @Test
    void aBookingThatFailedOnceIsNotStarvedByHealthyOnes() throws Exception {
        List<UUID> healthy = waiting("hold-order-healthy-", 5);
        UUID failed = waiting("hold-order-failed-", 1).get(0);
        // the healthy ones were looked at before and are due again; the failed one has been due for longer than them
        for (UUID id : healthy) {
            h.jdbc.update("INSERT INTO sweep_state VALUES (?, 'MISSING_EVENT', 0, now() - interval '1 second')", id);
        }
        h.jdbc.update("INSERT INTO sweep_state VALUES (?, 'MISSING_EVENT', 1, now() - interval '10 seconds')", failed);

        int rounds = 0;
        boolean served = false;
        while (!served && rounds < 3) {
            rounds++;
            for (UUID id : claim(2)) {
                served |= id.equals(failed);
                sweeps().later(id, Sweep.MISSING_EVENT, 0, Duration.ZERO);
            }
        }

        assertThat(served).as("served within %s batches", rounds).isTrue();
        assertThat(rounds).isEqualTo(1);
    }

    /** A booking never looked at waits from the moment it became due, not from the payment request before that. */
    @Test
    void aNewlyDueBookingDoesNotOvertakeOneWaitingLonger() throws Exception {
        UUID retried = waiting("hold-order-retried-", 1).get(0);
        UUID fresh = waiting("hold-order-fresh-", 1).get(0);
        h.requestedAgo(fresh, "61 seconds"); // due for 1 s
        h.jdbc.update("INSERT INTO sweep_state VALUES (?, 'MISSING_EVENT', 2, now() - interval '30 seconds')", retried);

        assertThat(claim(1)).containsExactly(retried);
        assertThat(claim(1)).containsExactly(fresh);
    }

    @Test
    void twoSweepersClaimDisjointBookings() throws Exception {
        List<UUID> all = waiting("hold-disjoint-", 4);
        TransactionTemplate tx = new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class));
        List<UUID> first = new ArrayList<>();
        List<UUID> meanwhile = new ArrayList<>();

        tx.executeWithoutResult(s -> {
            first.addAll(claim(2));
            // a second replica while the first claim is not committed yet: it neither waits nor takes the same rows
            try {
                meanwhile.addAll(CompletableFuture.supplyAsync(() -> claim(3)).get(10, TimeUnit.SECONDS));
            } catch (Exception e) {
                throw new IllegalStateException("the second claim waited for the first", e);
            }
        });

        assertThat(first).hasSize(2);
        assertThat(meanwhile).hasSize(2).doesNotContainAnyElementsOf(first);
        assertThat(claim(10)).as("all are leased").doesNotContainAnyElementsOf(all);
    }
}
