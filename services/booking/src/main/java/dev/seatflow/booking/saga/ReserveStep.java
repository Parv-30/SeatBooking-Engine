package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.seat.ReleaseResult;
import dev.seatflow.booking.seat.ReserveCommand;
import dev.seatflow.booking.seat.ReserveResult;
import dev.seatflow.booking.seat.SeatClient;
import dev.seatflow.booking.store.Booking;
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
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The {@code RESERVE_SEATS} step (RFC 0002 6.3): B2 commits, then Seat is asked (outside any transaction), then one
 * transaction with the booking locked takes the booking where the answer says. Seat inserts the durable
 * {@code PENDING_PAYMENT} rows before any charge, so nothing here starts a payment.
 *
 * <ul>
 *   <li>{@code Reserved}, same seat set, more than the pay margin left: B3 (versions, {@code reserved_until},
 *       {@code pay_by = reservedUntil - margin}, {@code BookingAwaitingPayment}).</li>
 *   <li>{@code Reserved} with too little time: B4 and a {@code RELEASE_SEATS} step ({@code RESERVE_FAILED}).
 *       With another seat set: B4, and the whole answer is released directly after the commit (Seat refuses a
 *       release that does not name every seat of the booking).</li>
 *   <li>{@code Rejected}: B4. {@code ContractBug}: B4 {@code INTERNAL_CONTRACT} and an alert.</li>
 *   <li>{@code Retry}: the step is retried with back-off and the booking does not move (the hold is kept, RFC 0001
 *       amendment 1), until {@code reserve_deadline}; then B4. Rows Booking never learned about expire by themselves.</li>
 * </ul>
 *
 * The {@code deadline} sent is always the stored {@code reserve_deadline}. If the booking is no longer
 * {@code RESERVING_SEATS} when the answer arrives, a booking that is alive (another worker already took B3) needs
 * nothing, and a booking that is dead gets what was reserved released.
 */
@Component
public class ReserveStep implements SagaStepHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ReserveStep.class);
    static final String RELEASE_REASON = "RESERVE_FAILED";
    static final String STALE_RELEASE_REASON = "RESERVE_STALE";
    /** The booking no longer wants seats it may hold in Seat. */
    private static final Set<BookingStatus> DEAD = Set.of(BookingStatus.FAILED_SEATS_UNAVAILABLE,
            BookingStatus.FAILED_PAYMENT, BookingStatus.EXPIRED, BookingStatus.CANCELLED,
            BookingStatus.CANCELLATION_PENDING, BookingStatus.REFUNDED, BookingStatus.REFUND_PENDING);
    /**
     * Seat answers 400 when less than a second is left (RFC 0002 6.3) and its clock is the database's, not ours: within
     * this margin of {@code reserve_deadline} the booking is treated as past it, so that edge is a B4 and not a false
     * {@code INTERNAL_CONTRACT} alert.
     */
    static final Duration DEADLINE_MARGIN = Duration.ofMillis(1500);
    private static final Actor SYSTEM = new Actor("booking", "system");

    private record Work(Booking booking, Set<String> seatIds) {
    }

    private final BookingStore bookings;
    private final SagaStore sagas;
    private final SeatClient seat;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SagaAlerts alerts;
    private final Duration payMargin;

    public ReserveStep(BookingStore bookings, SagaStore sagas, SeatClient seat, OutboxWriter outbox,
            PlatformTransactionManager transactions, Clock clock, SagaAlerts alerts,
            @Value("${booking.pay-margin:60s}") Duration payMargin) {
        this.bookings = bookings;
        this.sagas = sagas;
        this.seat = seat;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
        this.alerts = alerts;
        this.payMargin = payMargin;
    }

    @Override
    public Step step() {
        return Step.RESERVE_SEATS;
    }

    @Override
    public StepOutcome run(UUID bookingId) {
        String owner = SagaRunner.currentOwner();
        Work work = tx.execute(s -> start(bookingId));
        if (work == null) {
            return new StepOutcome.Done(); // not ours any more: reserved, failed or gone
        }
        Booking b = work.booking();
        ReserveResult result;
        // this service's clock on purpose: it also wrote reserveDeadline, and the margin covers Seat's. The deadline
        // sweep (database clock) is only the backstop, so a skew moves that backstop by the skew and nothing else.
        if (!clock.instant().isBefore(b.reserveDeadline().minus(DEADLINE_MARGIN))) {
            result = new ReserveResult.Retry("RESERVE_DEADLINE"); // Seat would answer 400; conclude fails the booking
        } else {
            result = seat.reserve(new ReserveCommand(bookingId, b.showId(), b.holdId(), b.userId(), b.showVersion(),
                    b.fencingGeneration(), b.fencingCounter(), b.reserveDeadline()));
        }
        var mismatched = new java.util.concurrent.atomic.AtomicReference<Map<String, Long>>();
        StepOutcome outcome = tx.execute(s -> conclude(bookingId, owner, work.seatIds(), result, s, mismatched));
        Map<String, Long> toFree = mismatched.get();
        if (toFree != null) {
            // Seat refuses a partial release (it must name every seat of the booking), so the full answer is released
            // here, after the commit, and not through a step that only knows the booking's own seats. Best effort: a
            // failure leaves the rows to expire with the reservation window.
            ReleaseResult freed = seat.release(bookingId, toFree, RELEASE_REASON);
            if (freed != ReleaseResult.RELEASED) {
                alerts.raise("seat_set_mismatch_release_failed", bookingId, freed.name());
            }
        }
        return outcome;
    }

    /** B2 (PENDING to RESERVING_SEATS) if needed; null when the booking is past reserving. */
    private Work start(UUID bookingId) {
        Booking b = bookings.lock(bookingId).orElse(null);
        if (b == null) {
            return null;
        }
        if (b.status() == BookingStatus.PENDING) {
            Code code = BookingMachine.decide(b.status(), Trigger.RESERVE_START, b.facts());
            if (!bookings.move(b, Trigger.RESERVE_START, code, Map.of())) {
                throw new IllegalStateException("B2 lost under the row lock");
            }
        } else if (b.status() != BookingStatus.RESERVING_SEATS) {
            return null;
        }
        return new Work(b, new TreeSet<>(bookings.seatIds(bookingId)));
    }

    private StepOutcome conclude(UUID bookingId, String owner, Set<String> seatIds, ReserveResult result,
            org.springframework.transaction.TransactionStatus txStatus,
            java.util.concurrent.atomic.AtomicReference<Map<String, Long>> mismatched) {
        Booking b = bookings.lock(bookingId).orElseThrow();
        Instant now = clock.instant();
        if (b.status() != BookingStatus.RESERVING_SEATS) {
            return settleElsewhere(b, owner, result, txStatus, now);
        }
        return switch (result) {
            case ReserveResult.Reserved reserved -> {
                boolean sameSet = reserved.versions().keySet().equals(seatIds);
                if (!sameSet) {
                    alerts.raise("seat_set_mismatch", bookingId, "seat answered another seat set");
                    StepOutcome failed = fail(b, owner, "SEAT_SET_MISMATCH", Map.of(), txStatus, now);
                    if (!txStatus.isRollbackOnly()) {
                        mismatched.set(reserved.versions());
                    }
                    yield failed;
                }
                if (!reserved.reservedUntil().isAfter(now.plus(payMargin))) {
                    yield fail(b, owner, "RESERVATION_TOO_SHORT", reserved.versions(), txStatus, now);
                }
                yield awaitPayment(b, owner, reserved, txStatus);
            }
            case ReserveResult.Rejected rejected -> fail(b, owner, rejected.code(), Map.of(), txStatus, now);
            case ReserveResult.ContractBug bug -> {
                alerts.raise("seat_contract_bug", bookingId, bug.code());
                yield fail(b, owner, "INTERNAL_CONTRACT", Map.of(), txStatus, now);
            }
            case ReserveResult.Retry retry -> now.isBefore(b.reserveDeadline().minus(DEADLINE_MARGIN))
                    ? new StepOutcome.Retry(retry.code())
                    : fail(b, owner, "RESERVE_DEADLINE", Map.of(), txStatus, now);
        };
    }

    /** B3. */
    private StepOutcome awaitPayment(Booking b, String owner, ReserveResult.Reserved reserved,
            org.springframework.transaction.TransactionStatus txStatus) {
        if (!sagas.done(b.bookingId(), Step.RESERVE_SEATS, owner)) {
            txStatus.setRollbackOnly(); // another worker holds this step
            return new StepOutcome.Done();
        }
        Instant payBy = reserved.reservedUntil().minus(payMargin);
        Code code = BookingMachine.decide(b.status(), Trigger.RESERVE_OK, b.facts());
        Map<String, Object> columns = new HashMap<>();
        columns.put("reserved_until", reserved.reservedUntil());
        columns.put("pay_by", payBy);
        if (!bookings.move(b, Trigger.RESERVE_OK, code, columns)) {
            throw new IllegalStateException("B3 lost under the row lock");
        }
        bookings.storeOwnershipVersions(b.bookingId(), reserved.versions());
        outbox.add(new EventDraft("BookingAwaitingPayment", b.bookingId().toString(), SYSTEM, null,
                JsonPayload.of("bookingId", b.bookingId().toString(), "showId", b.showId(),
                        "reservedUntil", reserved.reservedUntil().toString(), "payBy", payBy.toString())),
                CreateBooking.TOPIC, b.bookingId().toString());
        return new StepOutcome.Done();
    }

    /** B4, and a release step for whatever Booking knows Seat holds. The card token is gone with the booking's end. */
    private StepOutcome fail(Booking b, String owner, String reason, Map<String, Long> known,
            org.springframework.transaction.TransactionStatus txStatus, Instant now) {
        if (!sagas.done(b.bookingId(), Step.RESERVE_SEATS, owner)) {
            txStatus.setRollbackOnly();
            return new StepOutcome.Done();
        }
        Code code = BookingMachine.decide(b.status(), Trigger.RESERVE_REJECTED, b.facts());
        Map<String, Object> columns = new HashMap<>();
        columns.put("status_reason", reason);
        columns.put("card_token", null);
        if (!bookings.move(b, Trigger.RESERVE_REJECTED, code, columns)) {
            throw new IllegalStateException("B4 lost under the row lock");
        }
        if (!known.isEmpty()) {
            bookings.storeOwnershipVersions(b.bookingId(), known);
            sagas.schedule(b.bookingId(), Saga.CHECKOUT, Step.RELEASE_SEATS, RELEASE_REASON,
                    now.plus(CreateBooking.RESERVE_WINDOW));
        }
        outbox.add(new EventDraft("BookingFailed", b.bookingId().toString(), SYSTEM, null,
                JsonPayload.of("bookingId", b.bookingId().toString(), "showId", b.showId(),
                        "status", BookingMachine.target(code.transition()).name(), "reason", reason)),
                CreateBooking.TOPIC, b.bookingId().toString());
        LOG.atInfo().addKeyValue("bookingId", b.bookingId()).addKeyValue("reason", reason).log("reserve failed (B4)");
        return new StepOutcome.Done();
    }

    /**
     * The booking moved on while Seat was asked. Alive (another worker already took B3, which stored the same
     * versions): nothing to do. Dead: what Seat reserved is released.
     */
    private StepOutcome settleElsewhere(Booking b, String owner, ReserveResult result,
            org.springframework.transaction.TransactionStatus txStatus, Instant now) {
        if (!sagas.done(b.bookingId(), Step.RESERVE_SEATS, owner)) {
            txStatus.setRollbackOnly();
            return new StepOutcome.Done();
        }
        if (result instanceof ReserveResult.Reserved reserved && DEAD.contains(b.status())) {
            bookings.storeOwnershipVersions(b.bookingId(), reserved.versions());
            sagas.schedule(b.bookingId(), Saga.CHECKOUT, Step.RELEASE_SEATS, STALE_RELEASE_REASON,
                    now.plus(CreateBooking.RESERVE_WINDOW));
        }
        return new StepOutcome.Done();
    }

    /** Minimal JSON object text for the flat event payloads here; values are escaped. */
    static final class JsonPayload {
        private JsonPayload() {
        }

        static String of(String... pairs) {
            var node = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
            for (int i = 0; i < pairs.length; i += 2) {
                node.put(pairs[i], pairs[i + 1]);
            }
            return node.toString();
        }
    }
}
