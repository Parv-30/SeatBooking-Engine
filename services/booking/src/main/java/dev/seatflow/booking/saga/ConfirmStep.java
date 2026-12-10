package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.BookingTransitions;
import dev.seatflow.booking.app.TicketConflictException;
import dev.seatflow.booking.app.TriggerData;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.seat.ConfirmResult;
import dev.seatflow.booking.seat.SeatClient;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The {@code CONFIRM_SEATS} step (RFC 0002 6.6): ask Seat, outside any transaction, to confirm every seat at its stored
 * ownership version, then apply the answer. Idempotent: a replay of a confirm Seat already did is a 200.
 *
 * <ul>
 *   <li>{@code CONFIRMED}: B14 (tickets and {@code BookingConfirmed}).</li>
 *   <li>{@code LOST}: B15, the one answer that compensates.</li>
 *   <li>{@code RETRY}: back-off without limit and never compensate: Seat may have committed.</li>
 *   <li>{@code BUG} or a ticket conflict: STUCK and alerted, the booking unchanged.</li>
 * </ul>
 */
@Component
public class ConfirmStep implements SagaStepHandler {

    static final Duration PENDING_ALERT_AFTER = Duration.ofSeconds(60);

    private record Work(Map<String, Long> versions, boolean complete) {
    }

    private final BookingStore bookings;
    private final SeatClient seat;
    private final BookingTransitions transitions;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SagaAlerts alerts;

    public ConfirmStep(BookingStore bookings, SeatClient seat, BookingTransitions transitions,
            PlatformTransactionManager transactions, Clock clock, SagaAlerts alerts) {
        this.bookings = bookings;
        this.seat = seat;
        this.transitions = transitions;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
        this.alerts = alerts;
    }

    @Override
    public Step step() {
        return Step.CONFIRM_SEATS;
    }

    @Override
    public StepOutcome run(UUID bookingId) {
        Work work = tx.execute(s -> {
            Booking b = bookings.lock(bookingId).orElse(null);
            if (b == null || b.status() != BookingStatus.CONFIRMING_SEATS) {
                return null;
            }
            Map<String, Long> versions = bookings.ownershipVersions(bookingId);
            return new Work(versions, versions.keySet().equals(new TreeSet<>(bookings.seatIds(bookingId))));
        });
        if (work == null) {
            return new StepOutcome.Done(); // confirmed by SeatsConfirmed, compensating, or gone
        }
        if (!work.complete()) {
            return new StepOutcome.Stuck("NO_OWNERSHIP_VERSIONS");
        }
        ConfirmResult result = seat.confirm(bookingId, work.versions());
        return switch (result) {
            case CONFIRMED -> {
                try {
                    transitions.apply(bookingId, Trigger.CONFIRM_OK, TriggerData.NONE);
                } catch (TicketConflictException conflict) {
                    yield new StepOutcome.Stuck("TICKET_CONFLICT");
                }
                yield new StepOutcome.Done();
            }
            case LOST -> {
                transitions.apply(bookingId, Trigger.RESERVATION_LOST, TriggerData.NONE);
                yield new StepOutcome.Done();
            }
            case RETRY -> {
                Instant since = bookings.updatedAt(bookingId);
                if (since != null && clock.instant().isAfter(since.plus(PENDING_ALERT_AFTER))) {
                    alerts.raise("confirm_pending_over_60s", bookingId, "seat confirm keeps failing");
                }
                yield new StepOutcome.Retry("SEAT_RETRY");
            }
            case BUG -> new StepOutcome.Stuck("SEAT_CONTRACT");
        };
    }
}
