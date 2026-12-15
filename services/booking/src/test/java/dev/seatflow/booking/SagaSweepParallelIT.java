package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The saga sweep runs its claimed steps on a bounded pool (RFC 0002 6.7, F28): no step runs twice, not even by two
 * replicas and overlapping passes; a crashed worker's batch is taken over after its leases lapse; one failing step does
 * not stop the others; stopping hands back what has not started; a step that waited too long for a thread is handed back
 * instead of running on a lease that is about to lapse.
 */
@Testcontainers
class SagaSweepParallelIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static final int SEATS = 400;
    private static final AtomicInteger NEXT_SEAT = new AtomicInteger();
    private static CheckoutHarness h;
    private static CheckoutHarness replica;

    private static String pricing() {
        StringBuilder seats = new StringBuilder();
        for (int i = 0; i < SEATS; i++) {
            seats.append(i == 0 ? "" : ",").append("\"S").append(i).append("\":\"GOLD\"");
        }
        return "{\"shows\": {\"show-1\": {\"showVersion\": 1, \"status\": \"ON_SALE\", \"startsInHours\": 72, "
                + "\"venueTz\": \"Asia/Kolkata\", \"movieTitle\": \"The Long Night\", \"venueName\": \"Orion Cinemas\", "
                + "\"screenName\": \"Screen 2\", \"currency\": \"INR\", \"tiers\": {\"GOLD\": 25000}, \"seatTiers\": {"
                + seats + "}}}}";
    }

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.startWithPricing(POSTGRES, pricing());
        replica = CheckoutHarness.startWithPricing(POSTGRES, pricing());
    }

    @AfterAll
    static void stop() throws Exception {
        replica.close();
        h.close();
    }

    /** {@code n} bookings settled and waiting for Seat to confirm, one fresh seat each. */
    private static List<UUID> confirming(CheckoutHarness on, int n) throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int seat = NEXT_SEAT.getAndIncrement();
            ids.add(on.confirming("hold-par-" + seat, "S" + seat));
        }
        return ids;
    }

    private static long confirmCalls(UUID id) {
        return h.seat.confirmCalls(id).size() + replica.seat.confirmCalls(id).size();
    }

    @Test
    void twoReplicasAndOverlappingPassesConfirmEachBookingOnce() throws Exception {
        List<UUID> ids = confirming(h, 48);
        h.seat.confirmLatency(Duration.ofMillis(150));
        replica.seat.confirmLatency(Duration.ofMillis(150));

        ExecutorService passes = Executors.newFixedThreadPool(6);
        List<Future<?>> running = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            CheckoutHarness on = i % 2 == 0 ? h : replica; // three overlapping passes on each replica
            running.add(passes.submit(() -> {
                for (int round = 0; round < 6; round++) {
                    on.sweep().tick();
                }
                return null;
            }));
        }
        for (Future<?> f : running) {
            f.get(90, TimeUnit.SECONDS);
        }
        passes.shutdownNow();
        h.seat.confirmLatency(Duration.ZERO);
        replica.seat.confirmLatency(Duration.ZERO);

        for (UUID id : ids) {
            assertThat(h.status(id)).isEqualTo("CONFIRMED");
            assertThat(confirmCalls(id)).as("one Seat confirm for " + id).isEqualTo(1);
            assertThat(h.tickets(id)).isEqualTo(1);
            assertThat(h.events(id).stream().filter("BookingConfirmed"::equals)).hasSize(1);
        }
        assertThat(h.seat.maxConcurrentConfirms()).as("bounded by the pool of one replica").isLessThanOrEqualTo(8);
        // How the 48 bookings split between the two replicas depends on the host: on a slow runner one replica can claim
        // nearly all of them. So parallelism must show on the busier replica; the pool limit holds on both.
        assertThat(replica.seat.maxConcurrentConfirms()).isLessThanOrEqualTo(8);
        assertThat(Math.max(h.seat.maxConcurrentConfirms(), replica.seat.maxConcurrentConfirms())).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aCrashedWorkersBatchIsTakenOverOnceItsLeasesLapse() throws Exception {
        List<UUID> ids = confirming(h, 10);
        SagaStore sagas = h.app.getBean(SagaStore.class);
        List<SagaStore.Claimed> dead = sagas.claimDue("dead-worker-1", Duration.ofSeconds(30), 10, List.of(Step.CONFIRM_SEATS));
        assertThat(dead).hasSize(10); // the worker claimed them and died before calling Seat

        h.sweep().tick();
        replica.sweep().tick();
        for (UUID id : ids) {
            assertThat(confirmCalls(id)).as("live leases: nobody runs the step").isZero();
            assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        }

        h.jdbc.update("UPDATE saga_state SET lease_expires_at = now() - interval '1 second' WHERE lease_owner = 'dead-worker-1'");
        h.sweep().tick();

        for (UUID id : ids) {
            assertThat(h.status(id)).isEqualTo("CONFIRMED");
            assertThat(confirmCalls(id)).isEqualTo(1);
            assertThat(h.saga(id)).containsEntry("status", "DONE");
        }
    }

    @Test
    void oneFailingStepDoesNotStopOrDelayTheOthers() throws Exception {
        List<UUID> ids = confirming(h, 8);
        h.seat.queueConfirm("status:503", "status:400"); // one retries, one is a contract bug (STUCK)

        h.sweep().tick();

        long confirmed = ids.stream().filter(id -> h.status(id).equals("CONFIRMED")).count();
        long retrying = ids.stream().filter(id -> h.saga(id).get("status").equals("ACTIVE")
                && Integer.valueOf(1).equals(h.saga(id).get("retry_count"))).count();
        long stuck = ids.stream().filter(id -> h.saga(id).get("status").equals("STUCK")).count();
        assertThat(confirmed).isEqualTo(6);
        assertThat(retrying).isEqualTo(1);
        assertThat(stuck).isEqualTo(1);
        for (UUID id : ids) {
            assertThat(h.saga(id).get("lease_owner")).as("every lease was given back or finished").isNull();
        }
        // the retrying one finishes on its next pass; the stuck one is for a person and is never claimed again
        h.jdbc.update("UPDATE saga_state SET next_retry_at = clock_timestamp() - interval '1 second' WHERE status = 'ACTIVE'");
        h.sweepUntilQuiet(3);
        assertThat(ids.stream().filter(id -> h.status(id).equals("CONFIRMED")).count()).isEqualTo(7);
        assertThat(ids.stream().filter(id -> h.saga(id).get("status").equals("STUCK")).count()).isEqualTo(1);
        h.jdbc.update("UPDATE saga_state SET status = 'DONE' WHERE status = 'STUCK' AND step = 'CONFIRM_SEATS'"); // tidy for later tests
    }

    @Test
    void aStepThatWaitedMoreThanHalfTheLeaseForAThreadIsHandedBackUnrun() throws Exception {
        try (CheckoutHarness slow = CheckoutHarness.startWithPricing(POSTGRES, pricing(), "--booking.saga.lease=2s",
                "--booking.saga.sweep.threads=2", "--booking.saga.sweep.batch=6")) {
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                int seat = NEXT_SEAT.getAndIncrement();
                ids.add(slow.confirming("hold-slow-" + seat, "S" + seat));
            }
            slow.seat.confirmLatency(Duration.ofMillis(700));

            assertThat(slow.runner().sweepOnce(6)).isEqualTo(6); // two threads: starts at 0, 0.7, 1.4 s; the lease is 2 s, half is 1 s

            long confirmed = ids.stream().filter(id -> slow.status(id).equals("CONFIRMED")).count();
            long unrun = ids.stream().filter(id -> slow.seat.confirmCalls(id).isEmpty()).count();
            assertThat(unrun).as("the last two never started").isEqualTo(2);
            assertThat(confirmed).isEqualTo(4);
            for (UUID id : ids) {
                if (slow.seat.confirmCalls(id).isEmpty()) {
                    assertThat(slow.saga(id)).containsEntry("status", "ACTIVE").containsEntry("retry_count", 0);
                    assertThat(slow.saga(id).get("lease_owner")).as("handed back at once").isNull();
                }
            }
            slow.seat.confirmLatency(Duration.ZERO);
            slow.sweepUntilQuiet(3);
            for (UUID id : ids) {
                assertThat(slow.status(id)).isEqualTo("CONFIRMED");
                assertThat(slow.seat.confirmCalls(id)).hasSize(1);
            }
        }
    }

    @Test
    void stoppingTheServiceLetsRunningStepsFinishAndHandsBackTheRest() throws Exception {
        List<UUID> ids = new ArrayList<>();
        CheckoutHarness doomed = CheckoutHarness.startWithPricing(POSTGRES, pricing(), "--booking.saga.sweep.threads=2",
                "--booking.saga.sweep.batch=6");
        for (int i = 0; i < 6; i++) {
            int seat = NEXT_SEAT.getAndIncrement();
            ids.add(doomed.confirming("hold-stop-" + seat, "S" + seat));
        }
        doomed.seat.confirmLatency(Duration.ofMillis(500));
        Thread pass = new Thread(() -> doomed.sweep().tick());
        pass.start();
        Thread.sleep(200); // two steps are inside the Seat call, four are waiting for a thread
        long closeStart = System.nanoTime();
        doomed.close(); // the SIGTERM path: the context is closed
        assertThat(Duration.ofNanos(System.nanoTime() - closeStart)).as("draining is bounded").isLessThan(Duration.ofSeconds(15));
        pass.join(10_000);

        int done = 0;
        int handedBack = 0;
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement st = c.createStatement()) {
            for (UUID id : ids) {
                try (ResultSet rs = st.executeQuery("SELECT b.status, s.status, s.lease_owner FROM booking.booking b "
                        + "JOIN booking.saga_state s USING (booking_id) WHERE b.booking_id = '" + id + "'")) {
                    assertThat(rs.next()).isTrue();
                    if (rs.getString(1).equals("CONFIRMED")) {
                        assertThat(rs.getString(2)).isEqualTo("DONE");
                        done++;
                    } else {
                        assertThat(rs.getString(1)).isEqualTo("CONFIRMING_SEATS");
                        assertThat(rs.getString(2)).isEqualTo("ACTIVE");
                        assertThat(rs.getString(3)).as("lease given back at shutdown").isNull();
                        handedBack++;
                    }
                }
            }
        }
        assertThat(done).as("the running steps finished and wrote their outcome").isEqualTo(2);
        assertThat(handedBack).isEqualTo(4);
        // the next process takes the rest, once each
        h.sweepUntilQuiet(3);
        for (UUID id : ids) {
            assertThat(h.status(id)).isEqualTo("CONFIRMED");
        }
    }
}
