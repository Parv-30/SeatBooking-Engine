package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F28: two workers, one lease; a stale holder's write loses; an overdue step is STUCK but keeps retrying. */
@Testcontainers
class SagaLeaseIT {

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
    void twoSweepsMakeOneSeatCallPerStep() throws Exception {
        List<UUID> ids = new ArrayList<>();
        h.seat.reserveLatency(Duration.ofMillis(250)); // long enough that overlapping workers would both call Seat
        for (int i = 0; i < 8; i++) {
            ids.add(h.create("hold-lease-" + i, "A1"));
        }
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> sweeps = new ArrayList<>();
        for (int w = 0; w < 3; w++) {
            sweeps.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < 4; i++) {
                    h.sweep().tick();
                }
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : sweeps) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        h.seat.reserveLatency(Duration.ZERO);

        Map<String, Long> perBooking = h.seat.reserveCalls().stream()
                .filter(c -> ids.stream().anyMatch(id -> id.toString().equals(c.body().path("bookingId").asText())))
                .collect(Collectors.groupingBy(c -> c.body().path("bookingId").asText(), Collectors.counting()));
        assertThat(perBooking).hasSize(8);
        assertThat(perBooking.values()).as("exactly one Seat call per step").containsOnly(1L);
        for (UUID id : ids) {
            assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
            assertThat(h.events(id)).containsExactly("BookingCreated", "BookingAwaitingPayment");
        }
    }

    @Test
    void aStaleLeaseHolderLosesOnTheStepAndOnTheBookingVersion() throws Exception {
        UUID id = h.create("hold-stale", "A1");
        SagaStore sagas = h.app.getBean(SagaStore.class);
        BookingStore bookings = h.app.getBean(BookingStore.class);
        TransactionTemplate tx = new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class));

        // worker A claims, reads the booking, and stalls
        assertThat(sagas.claim(id, "worker-A", Duration.ofSeconds(30), List.of(Step.RESERVE_SEATS))).isPresent();
        Booking seenByA = tx.execute(s -> bookings.lock(id).orElseThrow());
        h.sweep().tick(); // A's lease is live: nobody else runs the step
        assertThat(sagas.claim(id, "worker-B", Duration.ofSeconds(30), List.of(Step.RESERVE_SEATS))).isEmpty();
        assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString()))).isEmpty();

        // A's lease expires; the sweep (worker B) takes the step and finishes it
        h.jdbc.update("UPDATE saga_state SET lease_expires_at = now() - interval '1 second' WHERE booking_id = ?", id);
        h.sweepUntilQuiet(3);
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");

        // A wakes up: nothing it writes lands
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.retry(id, Step.RESERVE_SEATS, "worker-A", "LATE", Duration.ofSeconds(1))))).isFalse();
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.done(id, Step.RESERVE_SEATS, "worker-A")))).isFalse();
        var code = BookingMachine.decide(seenByA.status(), Trigger.RESERVE_START, seenByA.facts());
        assertThat(Boolean.TRUE.equals(tx.execute(s -> bookings.move(seenByA, Trigger.RESERVE_START, code, Map.of()))))
                .as("its booking snapshot is out of date: the version guard refuses").isFalse();
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingAwaitingPayment");
    }

    /** The {@code lease_owner = ?} guard on its own: the step is ACTIVE and leased to B, so only B's writes land. */
    @Test
    void aLateWorkerCannotWriteAStepAnotherWorkerLeased() throws Exception {
        UUID id = h.create("hold-owner", "A1");
        SagaStore sagas = h.app.getBean(SagaStore.class);
        TransactionTemplate tx = new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class));
        assertThat(sagas.claim(id, "worker-A", Duration.ofSeconds(30), List.of(Step.RESERVE_SEATS))).isPresent();
        h.jdbc.update("UPDATE saga_state SET lease_expires_at = now() - interval '1 second' WHERE booking_id = ?", id);
        assertThat(sagas.claim(id, "worker-B", Duration.ofSeconds(30), List.of(Step.RESERVE_SEATS))).isPresent();
        Map<String, Object> before = h.saga(id);
        assertThat(before).containsEntry("status", "ACTIVE").containsEntry("lease_owner", "worker-B");

        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.retry(id, Step.RESERVE_SEATS, "worker-A", "LATE", Duration.ofSeconds(1))))).isFalse();
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.done(id, Step.RESERVE_SEATS, "worker-A")))).isFalse();
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.stuck(id, Step.RESERVE_SEATS, "worker-A", "LATE")))).isFalse();
        assertThat(h.saga(id)).as("nothing A wrote landed").isEqualTo(before);

        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.retry(id, Step.RESERVE_SEATS, "worker-B", "OK", Duration.ofSeconds(1))))).isTrue();
    }

    @Test
    void everyClaimGetsItsOwnLeaseToken() {
        var runner = h.runner();
        String first = runner.newClaimToken();
        String second = runner.newClaimToken();
        assertThat(first).isNotEqualTo(second).startsWith(runner.owner()).isNotEqualTo(runner.owner());
    }

    @Test
    void anOverdueStepIsStuckAndCountedButTheBookingIsUntouchedAndItKeepsRetrying() throws Exception {
        UUID id = h.create("hold-overdue", "A1");
        MeterRegistry meters = h.app.getBean(MeterRegistry.class);
        double before = meters.counter("saga_stuck", "step", "RESERVE_SEATS").count();
        h.seat.queueReserve("reserve-generation-recovering");
        h.jdbc.update("UPDATE saga_state SET deadline_at = now() - interval '6 minutes' WHERE booking_id = ?", id);

        h.sweep().tick();

        assertThat(h.saga(id)).containsEntry("status", "STUCK").containsEntry("step", "RESERVE_SEATS")
                .containsEntry("retry_count", 1);
        assertThat(h.saga(id).get("next_retry_at")).isNotNull();
        assertThat(h.status(id)).as("the booking is not changed").isEqualTo("RESERVING_SEATS");
        assertThat(meters.counter("saga_stuck", "step", "RESERVE_SEATS").count()).isEqualTo(before + 1);

        h.makeDue(id);
        h.sweepUntilQuiet(3);

        assertThat(h.status(id)).as("a transient step keeps retrying past its deadline").isEqualTo("AWAITING_PAYMENT");
        assertThat(h.saga(id)).containsEntry("status", "DONE");
        h.sweepUntilQuiet(1);
        assertThat(meters.counter("saga_stuck", "step", "RESERVE_SEATS").count()).as("counted once").isEqualTo(before + 1);
    }

    @Test
    void aStepWithinItsDeadlineIsNotMarkedStuck() throws Exception {
        UUID id = h.create("hold-fresh", "A1");
        h.seat.queueReserve("reserve-generation-recovering");
        h.jdbc.update("UPDATE saga_state SET deadline_at = now() - interval '4 minutes' WHERE booking_id = ?", id);
        h.sweep().tick();
        assertThat(h.saga(id)).containsEntry("status", "ACTIVE");
    }
}
