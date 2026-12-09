package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.seat.ReleaseResult;
import dev.seatflow.booking.seat.SeatClient;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingDetail;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The {@code RELEASE_SEATS} step (RFC 0002 sections 5 and 7.2, "save, then free"): a conditional delete in Seat on
 * {@code booking_id} and {@code ownership_version}, with the reason the step was scheduled with. Idempotent: a seat
 * already released (or expired, or rebooked) is a 200 too, so a duplicate or late release is harmless.
 *
 * <ul>
 *   <li>{@code RELEASED}: done; in {@code CANCELLATION_PENDING} also B19 ({@code BookingCancelled}).</li>
 *   <li>{@code STALE} or {@code BUG}: never success. The step is STUCK and alerted, the booking unchanged.</li>
 *   <li>{@code RETRY}: back-off without limit, and an alert once a {@code CANCELLATION_PENDING} booking has waited
 *       more than 60 s.</li>
 * </ul>
 */
@Component
public class ReleaseStep implements SagaStepHandler {

    static final Duration PENDING_ALERT_AFTER = Duration.ofSeconds(60);
    private static final Actor SYSTEM = new Actor("booking", "system");

    private final BookingStore bookings;
    private final SagaStore sagas;
    private final SeatClient seat;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SagaAlerts alerts;

    public ReleaseStep(BookingStore bookings, SagaStore sagas, SeatClient seat, OutboxWriter outbox,
            PlatformTransactionManager transactions, Clock clock, SagaAlerts alerts) {
        this.bookings = bookings;
        this.sagas = sagas;
        this.seat = seat;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
        this.alerts = alerts;
    }

    @Override
    public Step step() {
        return Step.RELEASE_SEATS;
    }

    @Override
    public StepOutcome run(UUID bookingId) {
        String owner = SagaRunner.currentOwner();
        BookingDetail detail = bookings.detail(bookingId).orElse(null);
        if (detail == null) {
            return new StepOutcome.Done();
        }
        boolean cancelling = BookingStatus.CANCELLATION_PENDING.name().equals(detail.status());
        Map<String, Long> versions = bookings.ownershipVersions(bookingId);
        if (versions.isEmpty()) {
            if (cancelling) {
                // a cancelled booking must have seats to free: never complete it without one
                return new StepOutcome.Stuck("NO_OWNERSHIP_VERSIONS");
            }
            return new StepOutcome.Done(); // Seat never answered with versions: its rows expire by themselves
        }
        String reason = sagas.releaseReason(bookingId);
        ReleaseResult result = seat.release(bookingId, versions, reason == null ? "RELEASED" : reason);
        return switch (result) {
            case RELEASED -> tx.execute(s -> finish(bookingId, owner, s));
            case STALE -> new StepOutcome.Stuck("STALE_OWNERSHIP");
            case BUG -> new StepOutcome.Stuck("SEAT_CONTRACT");
            case RETRY -> {
                if (cancelling) {
                    Instant since = bookings.updatedAt(bookingId);
                    if (since != null && clock.instant().isAfter(since.plus(PENDING_ALERT_AFTER))) {
                        alerts.raise("release_pending_over_60s", bookingId, "seat release keeps failing");
                    }
                }
                yield new StepOutcome.Retry("SEAT_RETRY");
            }
        };
    }

    /** Release 200: the step is done, and B19 when the booking was waiting for exactly this. */
    private StepOutcome finish(UUID bookingId, String owner, org.springframework.transaction.TransactionStatus txStatus) {
        Booking b = bookings.lock(bookingId).orElseThrow();
        if (!sagas.done(bookingId, Step.RELEASE_SEATS, owner)) {
            txStatus.setRollbackOnly(); // another worker holds this step
            return new StepOutcome.Done();
        }
        if (b.status() == BookingStatus.CANCELLATION_PENDING) {
            Code code = BookingMachine.decide(b.status(), Trigger.RELEASED, b.facts());
            Map<String, Object> columns = new HashMap<>();
            columns.put("card_token", null);
            if (!bookings.move(b, Trigger.RELEASED, code, columns)) {
                throw new IllegalStateException("B19 lost under the row lock");
            }
            outbox.add(new EventDraft("BookingCancelled", bookingId.toString(), SYSTEM, null,
                    ReserveStep.JsonPayload.of("bookingId", bookingId.toString(), "showId", b.showId())),
                    CreateBooking.TOPIC, bookingId.toString());
        }
        return new StepOutcome.Done();
    }
}
