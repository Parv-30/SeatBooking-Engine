package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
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

/** RFC 0002 X16 and F41: after a decision that releases seats commits, the sweep releases them; a cancel frees, then completes. */
@Testcontainers
class ReleaseCrashIT {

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

    private record Decision(String name, BookingStatus from, Trigger trigger, String reason, boolean paymentRequested,
            BookingStatus target) {
    }

    private static TransactionTemplate tx() {
        return new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class));
    }

    /** A booking in {@code from} that Seat holds seats for (versions stored on both sides). */
    private UUID bookingIn(String hold, BookingStatus from, boolean paymentRequested) throws Exception {
        UUID id = h.create(hold, "A1", "A2");
        Map<String, Long> rows = new HashMap<>(Map.of("A1", 501L, "A2", 502L));
        h.seat.putRows(id, rows);
        rows.forEach((seat, v) -> h.jdbc.update(
                "UPDATE booking_seat SET ownership_version = ? WHERE booking_id = ? AND seat_id = ?", v, id, seat));
        h.jdbc.update("UPDATE booking SET status = ?, version = version + 1, "
                + "payment_requested_at = CASE WHEN ? THEN now() END, "
                + "cancellation = CASE WHEN ? THEN '{\"refundPaise\":90}'::jsonb END WHERE booking_id = ?",
                from.name(), paymentRequested, from == BookingStatus.CANCELLATION_PENDING, id);
        h.jdbc.update("UPDATE saga_state SET status = 'DONE' WHERE booking_id = ?", id);
        return id;
    }

    /** The decision's transaction: the transition and the release step commit together (what B4, B7, B9, B12, B13, B16 do). */
    private void decide(UUID id, Decision d) {
        SagaStore sagas = h.app.getBean(SagaStore.class);
        BookingStore bookings = h.app.getBean(BookingStore.class);
        Boolean moved = tx().execute(s -> {
            Booking b = bookings.lock(id).orElseThrow();
            var code = BookingMachine.decide(b.status(), d.trigger(), b.facts());
            assertThat(code.isMove()).as(d.name()).isTrue();
            boolean ok = bookings.move(b, d.trigger(), code, new HashMap<>());
            sagas.schedule(id, Saga.CHECKOUT, Step.RELEASE_SEATS, d.reason(), Instant.now().plusSeconds(600));
            return ok;
        });
        assertThat(moved).isTrue();
    }

    /** B7 for real: the customer pays, and Payment answers that there is and will be no payment. */
    private void realPaymentRejection(UUID id) throws Exception {
        h.jdbc.update("UPDATE booking SET pay_by = now() + interval '5 minutes' WHERE booking_id = ?", id);
        assertThat(h.pay(CheckoutHarness.USER, id, "tok_crashb7000").status()).isEqualTo(202);
        assertThat(h.booking(id)).containsEntry("card_token", "tok_crashb7000");
        h.payment.queueCreate("409:BOOKING_CLOSED");
        assertThat(h.runner().sweepOnce(10)).isEqualTo(1); // B7 commits; the release it scheduled has not run
        assertThat(h.booking(id)).containsEntry("card_token", null);
    }

    /** A decision made by the real consumer, from a booking that still holds its card token. */
    private void realEvent(UUID id, Decision d) {
        h.jdbc.update("UPDATE booking SET card_token = 'tok_notyetcleared' WHERE booking_id = ?", id);
        UUID paymentId = UUID.randomUUID();
        switch (d.name()) {
            case "B7e" -> h.deliver(Events.failed(id, paymentId, "CARD_DECLINED"));
            case "B12" -> h.deliver(Events.seatsExpired(id, Map.of("A1", 501L, "A2", 502L)));
            case "B16" -> h.deliver(Events.mismatched(id, paymentId, h.amount(id), 100, "INR"));
            default -> throw new IllegalArgumentException(d.name());
        }
        assertThat(h.booking(id)).as(d.name()).containsEntry("card_token", null);
    }

    // B7 (both its sources), B12 and B16 run the real code; B4 is real in ReserveStep
    // (ReserveDefinitiveIT.tooLittleTimeLeftFailsTheBookingAndReleasesOnce).
    // TODO(Task 35): B9 and B13 are SIMULATED here (decide + move + schedule in one transaction); the deadline sweep
    // must replace them with the real code and a crash test that also asserts card_token is null afterwards.
    @Test
    void eachDecision() throws Exception {
        List<Decision> decisions = List.of(
                new Decision("B4", BookingStatus.RESERVING_SEATS, Trigger.RESERVE_REJECTED, "RESERVE_FAILED", false,
                        BookingStatus.FAILED_SEATS_UNAVAILABLE),
                new Decision("B7", BookingStatus.AWAITING_PAYMENT, Trigger.PAYMENT_FAILED, "PAYMENT_FAILED", false,
                        BookingStatus.FAILED_PAYMENT),
                new Decision("B7e", BookingStatus.PAYMENT_UNKNOWN, Trigger.PAYMENT_FAILED, "PAYMENT_FAILED", true,
                        BookingStatus.FAILED_PAYMENT),
                new Decision("B9", BookingStatus.AWAITING_PAYMENT, Trigger.UNPAID_EXPIRY, "UNPAID_EXPIRY", false,
                        BookingStatus.EXPIRED),
                new Decision("B12", BookingStatus.AWAITING_PAYMENT, Trigger.SEATS_EXPIRED, "SEATS_EXPIRED", true,
                        BookingStatus.COMPENSATING),
                new Decision("B13", BookingStatus.PAYMENT_UNKNOWN, Trigger.UNKNOWN_DEADLINE, "UNKNOWN_DEADLINE", true,
                        BookingStatus.COMPENSATING),
                new Decision("B16", BookingStatus.AWAITING_PAYMENT, Trigger.SETTLED_BAD, "PAYMENT_MISMATCH", true,
                        BookingStatus.COMPENSATING));
        for (Decision d : decisions) {
            UUID id = bookingIn("hold-x16-" + d.name().toLowerCase(), d.from(), d.paymentRequested());
            switch (d.name()) {
                case "B7" -> realPaymentRejection(id);
                case "B7e", "B12", "B16" -> realEvent(id, d);
                default -> decide(id, d);
            }
            // the process dies here: the decision is committed, nothing has called Seat
            assertThat(h.status(id)).as(d.name()).isEqualTo(d.target().name());
            assertThat(h.saga(id)).as(d.name()).containsEntry("step", "RELEASE_SEATS").containsEntry("status", "ACTIVE")
                    .containsEntry("release_reason", d.reason());
            assertThat(h.seat.rows(id)).as(d.name() + ": still held").hasSize(2);

            h.sweepUntilQuiet(3); // the restarted service

            assertThat(h.seat.rows(id)).as(d.name() + ": released by the sweep").isEmpty();
            var calls = h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString())).toList();
            assertThat(calls).as(d.name()).hasSize(1);
            assertThat(calls.get(0).body().path("reason").asText()).isEqualTo(d.reason());
            assertThat(calls.get(0).body().path("ownershipVersions").path("A1").asLong()).isEqualTo(501L);
            assertThat(h.saga(id)).as(d.name()).containsEntry("status", "DONE");
            assertThat(h.status(id)).as(d.name() + ": the release does not move the booking").isEqualTo(d.target().name());
        }
    }

    @Test
    void aCancellationIsFreedFirstAndCancelledOnlyAfterTheSeatAnswered() throws Exception {
        UUID id = bookingIn("hold-cancel", BookingStatus.CANCELLATION_PENDING, false);
        h.jdbc.update("UPDATE booking SET cancellation = '{\"refundPaise\":90}'::jsonb, card_token = 'tok_test_9', "
                + "updated_at = now() - interval '2 minutes' WHERE booking_id = ?", id);
        new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class)).executeWithoutResult(
                s -> h.app.getBean(SagaStore.class).schedule(id, Saga.CANCEL, Step.RELEASE_SEATS, "CANCELLED",
                        Instant.now().plusSeconds(600)));
        MeterRegistry meters = h.app.getBean(MeterRegistry.class);
        double alerts = meters.counter("booking_alerts_total", "type", "release_pending_over_60s").count();
        h.seat.queueRelease("status:503");

        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).as("Seat is down: the booking stays pending, the seats stay held").isEqualTo("CANCELLATION_PENDING");
        assertThat(h.saga(id)).containsEntry("status", "ACTIVE").containsEntry("retry_count", 1);
        assertThat(meters.counter("booking_alerts_total", "type", "release_pending_over_60s").count())
                .as("pending for more than 60 s: alerted").isEqualTo(alerts + 1);

        h.makeDue(id);
        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.booking(id)).containsEntry("card_token", null);
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingCancelled");
        assertThat(h.seat.rows(id)).isEmpty();
        assertThat(h.saga(id)).containsEntry("status", "DONE");
        var calls = h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString())).toList();
        assertThat(calls.get(calls.size() - 1).body().path("reason").asText()).isEqualTo("CANCELLED");
    }

    @Test
    void aFreshPendingCancellationIsRetriedWithoutAnAlertYet() throws Exception {
        UUID id = bookingIn("hold-cancel-fresh", BookingStatus.CANCELLATION_PENDING, false);
        h.jdbc.update("UPDATE booking SET cancellation = '{\"refundPaise\":90}'::jsonb, updated_at = now() "
                + "WHERE booking_id = ?", id);
        new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class)).executeWithoutResult(
                s -> h.app.getBean(SagaStore.class).schedule(id, Saga.CANCEL, Step.RELEASE_SEATS, "CANCELLED",
                        Instant.now().plusSeconds(600)));
        MeterRegistry meters = h.app.getBean(MeterRegistry.class);
        double alerts = meters.counter("booking_alerts_total", "type", "release_pending_over_60s").count();
        h.seat.queueRelease("status:500");

        h.runner().runNow(id, BUDGET);

        assertThat(h.saga(id)).containsEntry("status", "ACTIVE").containsEntry("retry_count", 1);
        assertThat(meters.counter("booking_alerts_total", "type", "release_pending_over_60s").count()).isEqualTo(alerts);
    }

    @Test
    void aDuplicateReleaseAfterTheCancellationIsHarmless() throws Exception {
        UUID id = bookingIn("hold-cancel-dup", BookingStatus.CANCELLATION_PENDING, false);
        h.jdbc.update("UPDATE booking SET cancellation = '{\"refundPaise\":90}'::jsonb WHERE booking_id = ?", id);
        SagaStore sagas = h.app.getBean(SagaStore.class);
        for (int i = 0; i < 2; i++) {
            tx().executeWithoutResult(s -> sagas.schedule(id, Saga.CANCEL, Step.RELEASE_SEATS, "CANCELLED",
                    Instant.now().plusSeconds(600)));
            h.runner().runNow(id, BUDGET);
        }
        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.events(id).stream().filter("BookingCancelled"::equals)).hasSize(1);
    }
}
