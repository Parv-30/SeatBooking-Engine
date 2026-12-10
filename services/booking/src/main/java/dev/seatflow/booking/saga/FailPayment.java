package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * B7 (RFC 0002 5.1): a booking waiting for a payment that definitely did not happen fails. In one transaction with the
 * booking locked: {@code FAILED_PAYMENT}, the card token gone, the seat release scheduled ({@code PAYMENT_FAILED}),
 * {@code PaymentResolved} when Seat was told to keep the seats (the seat flag rule), and {@code BookingFailed}.
 */
@Component
public class FailPayment {

    static final String RELEASE_REASON = "PAYMENT_FAILED";
    private static final Actor SYSTEM = new Actor("booking", "system");
    private static final Logger LOG = LoggerFactory.getLogger(FailPayment.class);

    private final BookingStore bookings;
    private final SagaStore sagas;
    private final OutboxWriter outbox;
    private final Clock clock;

    public FailPayment(BookingStore bookings, SagaStore sagas, OutboxWriter outbox, Clock clock) {
        this.bookings = bookings;
        this.sagas = sagas;
        this.outbox = outbox;
        this.clock = clock;
    }

    /**
     * @param b a booking locked by this transaction, in {@code AWAITING_PAYMENT} or {@code PAYMENT_UNKNOWN}
     * @param reason why, as the booking's {@code status_reason}
     * @param causationId the consumed event that says so, or null (a step or a sweep)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(Booking b, String reason, String causationId) {
        if (b.status() != BookingStatus.AWAITING_PAYMENT && b.status() != BookingStatus.PAYMENT_UNKNOWN) {
            throw new IllegalStateException("B7 does not start in " + b.status());
        }
        Code code = BookingMachine.decide(b.status(), Trigger.PAYMENT_FAILED, b.facts());
        Map<String, Object> columns = new HashMap<>();
        columns.put("status_reason", reason);
        columns.put("card_token", null);
        if (!bookings.move(b, Trigger.PAYMENT_FAILED, code, columns)) {
            throw new IllegalStateException("B7 lost under the row lock");
        }
        sagas.schedule(b.bookingId(), Saga.CHECKOUT, Step.RELEASE_SEATS, RELEASE_REASON,
                clock.instant().plus(CreateBooking.RESERVE_WINDOW));
        String id = b.bookingId().toString();
        if (b.seatFlaggedAt() != null) {
            outbox.add(new EventDraft("PaymentResolved", id, SYSTEM, causationId,
                    ReserveStep.JsonPayload.of("bookingId", id, "showId", b.showId(), "resolution", "FAILED")),
                    CreateBooking.TOPIC, id);
        }
        outbox.add(new EventDraft("BookingFailed", id, SYSTEM, causationId,
                ReserveStep.JsonPayload.of("bookingId", id, "showId", b.showId(),
                        "status", BookingMachine.target(code.transition()).name(), "reason", reason)),
                CreateBooking.TOPIC, id);
        LOG.atInfo().addKeyValue("bookingId", b.bookingId()).addKeyValue("reason", reason).log("payment failed (B7)");
    }
}
