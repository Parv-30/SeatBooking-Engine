package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F20: a release answered STALE_OWNERSHIP (or SEAT_CONFIRMED, 400) is never success: STUCK, alerted, booking untouched. */
@Testcontainers
class ReleaseStaleIT {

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

    /** A booking in AWAITING_PAYMENT through the real reserve step, with a release step scheduled for it. */
    private UUID awaitingPaymentWithRelease(String hold) throws Exception {
        UUID id = h.create(hold, "A1", "A2");
        h.runner().runNow(id, BUDGET);
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        scheduleRelease(id, "PAYMENT_FAILED");
        return id;
    }

    private void scheduleRelease(UUID id, String reason) {
        new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class)).executeWithoutResult(
                s -> h.app.getBean(SagaStore.class).schedule(id, Saga.CHECKOUT, Step.RELEASE_SEATS, reason,
                        Instant.now().plus(Duration.ofMinutes(10))));
    }

    @Test
    void neverSucceeds() throws Exception {
        UUID id = awaitingPaymentWithRelease("hold-stale-1");
        Map<String, Long> rowsBefore = h.seat.rows(id);
        // Booking holds wrong versions
        h.jdbc.update("UPDATE booking_seat SET ownership_version = ownership_version + 1000 WHERE booking_id = ?", id);
        Map<String, Object> bookingBefore = h.booking(id);
        MeterRegistry meters = h.app.getBean(MeterRegistry.class);
        double alerts = meters.counter("booking_alerts_total", "type", "saga_stuck").count();
        double stuck = meters.counter("saga_stuck", "step", "RELEASE_SEATS").count();

        h.runner().runNow(id, BUDGET);

        assertThat(h.saga(id)).containsEntry("status", "STUCK").containsEntry("step", "RELEASE_SEATS")
                .containsEntry("last_error_code", "STALE_OWNERSHIP").containsEntry("next_retry_at", null);
        assertThat(h.booking(id)).as("the booking is not changed").isEqualTo(bookingBefore);
        assertThat(h.seat.rows(id)).as("Seat still holds the seats: not a success").isEqualTo(rowsBefore);
        assertThat(meters.counter("booking_alerts_total", "type", "saga_stuck").count()).isEqualTo(alerts + 1);
        assertThat(meters.counter("saga_stuck", "step", "RELEASE_SEATS").count()).isEqualTo(stuck + 1);

        // stopped for a person: later sweeps do not call Seat, and a late worker cannot revive it
        int calls = h.seat.releaseCalls().size();
        h.sweepUntilQuiet(3);
        assertThat(h.seat.releaseCalls()).hasSize(calls);
        var sagas = h.app.getBean(SagaStore.class);
        var tx = new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class));
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.retry(id, Step.RELEASE_SEATS, h.runner().owner(), "LATE", Duration.ZERO)))).isFalse();
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.done(id, Step.RELEASE_SEATS, h.runner().owner())))).isFalse();
        assertThat(h.saga(id)).containsEntry("status", "STUCK").containsEntry("next_retry_at", null);
    }

    @Test
    void aConfirmedSeatOrABadRequestIsAContractBugAlsoStuck() throws Exception {
        UUID id = awaitingPaymentWithRelease("hold-stale-2");
        h.seat.queueRelease("release-confirmed");

        h.runner().runNow(id, BUDGET);

        assertThat(h.saga(id)).containsEntry("status", "STUCK").containsEntry("last_error_code", "SEAT_CONTRACT");
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
    }

    @Test
    void aCancellationWaitingForTheReleaseStaysPendingWhenTheReleaseIsStale() throws Exception {
        UUID id = h.create("hold-stale-3", "A1");
        h.runner().runNow(id, BUDGET);
        h.jdbc.update("UPDATE booking SET status = 'CANCELLATION_PENDING', cancellation = '{\"refundPaise\":1}'::jsonb "
                + "WHERE booking_id = ?", id);
        h.jdbc.update("UPDATE booking_seat SET ownership_version = ownership_version + 1000 WHERE booking_id = ?", id);
        scheduleRelease(id, "CANCELLED");

        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("CANCELLATION_PENDING");
        assertThat(h.saga(id)).containsEntry("status", "STUCK");
        assertThat(h.events(id)).doesNotContain("BookingCancelled");
    }

    @Test
    void aStuckStepIsVisibleAsAStandingGaugeAndAlertAndAnOperatorCanRequeueIt() throws Exception {
        UUID id = awaitingPaymentWithRelease("hold-stale-4");
        Map<String, Long> rows = h.seat.rows(id);
        h.jdbc.update("UPDATE booking_seat SET ownership_version = ownership_version + 1000 WHERE booking_id = ?", id);
        h.runner().runNow(id, BUDGET);
        assertThat(h.saga(id)).containsEntry("status", "STUCK");

        MeterRegistry meters = h.app.getBean(MeterRegistry.class);
        double standing = meters.counter("booking_alerts_total", "type", "saga_stuck_standing").count();
        h.sweep().tick();
        assertThat(meters.get("saga_stuck_current").tag("step", "RELEASE_SEATS").gauge().value()).isGreaterThanOrEqualTo(1.0);
        assertThat(meters.counter("booking_alerts_total", "type", "saga_stuck_standing").count())
                .as("alerted while stuck").isEqualTo(standing + 1);
        h.sweep().tick();
        assertThat(meters.counter("booking_alerts_total", "type", "saga_stuck_standing").count())
                .as("then every interval (5 min), not every tick").isEqualTo(standing + 1);

        var sagas = h.app.getBean(SagaStore.class);
        var tx = new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class));
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.requeue(id, Step.START_PAYMENT)))).as("another step kind").isFalse();
        // the operator fixes the versions, then requeues
        rows.forEach((seat, v) -> h.jdbc.update(
                "UPDATE booking_seat SET ownership_version = ? WHERE booking_id = ? AND seat_id = ?", v, id, seat));
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.requeue(id, Step.RELEASE_SEATS)))).isTrue();
        assertThat(h.saga(id)).containsEntry("status", "ACTIVE").containsEntry("retry_count", 0);
        assertThat(Boolean.TRUE.equals(tx.execute(s -> sagas.requeue(id, Step.RELEASE_SEATS)))).as("no longer stuck").isFalse();

        h.runner().runNow(id, BUDGET);
        assertThat(h.saga(id)).containsEntry("status", "DONE");
        assertThat(h.seat.rows(id)).isEmpty();
        h.sweep().tick();
        long stuckRows = h.jdbc.queryForObject(
                "SELECT count(*) FROM saga_state WHERE status = 'STUCK' AND step = 'RELEASE_SEATS'", Long.class);
        assertThat(meters.get("saga_stuck_current").tag("step", "RELEASE_SEATS").gauge().value())
                .as("the gauge follows the table").isEqualTo((double) stuckRows);
    }
}
