package dev.seatflow.booking.cancel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.Cancellation;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.ticket.TicketStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What B17 writes, whoever decided it (the customer, or the show being cancelled): tickets {@code VOID}, the
 * {@code cancellation} document, {@code CANCELLATION_PENDING}, the seat release step, {@code CancellationDecided} and
 * {@code RefundRequested}. In the caller's transaction, with the booking row locked.
 */
@Component
public class CancelDecision {

    /** The one release reason with which Seat frees confirmed seats. */
    static final String RELEASE_REASON = "CANCELLED";
    private static final Logger LOG = LoggerFactory.getLogger(CancelDecision.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BookingStore bookings;
    private final TicketStore tickets;
    private final SagaStore sagas;
    private final OutboxWriter outbox;

    public CancelDecision(BookingStore bookings, TicketStore tickets, SagaStore sagas, OutboxWriter outbox) {
        this.bookings = bookings;
        this.tickets = tickets;
        this.sagas = sagas;
        this.outbox = outbox;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Booking b, Trigger trigger, Code code, Cancellation decision, Actor actor, String causationId,
            Instant now) {
        String id = b.bookingId().toString();
        ObjectNode document = JSON.createObjectNode().put("trigger", decision.trigger())
                .put("idempotencyKey", decision.idempotencyKey()).put("slabPercent", decision.slabPercent())
                .put(BookingStore.CANCELLATION_REFUND_KEY, decision.refundPaise())
                .put(BookingStore.CANCELLATION_FEE_KEY, decision.feePaise()).put("policyId", decision.policyId())
                .put("actorId", actor.id()).put("decidedAt", now.toString());
        tickets.voidAll(b.bookingId());
        Map<String, Object> columns = new HashMap<>();
        columns.put("cancellation", document.toString());
        columns.put("refund_status", "REQUESTED");
        columns.put("card_token", null);
        if (!bookings.move(b, trigger, code, columns)) {
            throw new IllegalStateException("B17 lost under the row lock");
        }
        sagas.schedule(b.bookingId(), Saga.CANCEL, Step.RELEASE_SEATS, RELEASE_REASON,
                now.plus(CreateBooking.RESERVE_WINDOW));
        ObjectNode decided = JSON.createObjectNode().put("bookingId", id).put("showId", b.showId())
                .put("slabPercent", decision.slabPercent()).put("refundPaise", decision.refundPaise())
                .put("feePaise", decision.feePaise()).put("trigger", decision.trigger())
                .put("policyId", decision.policyId());
        outbox.add(new EventDraft("CancellationDecided", id, actor, causationId, decided.toString()),
                CreateBooking.TOPIC, id);
        outbox.add(new EventDraft("RefundRequested", id, actor, causationId,
                CancelService.refundRequest(b.bookingId(), decision).toString()), CreateBooking.TOPIC, id);
        LOG.atInfo().addKeyValue("bookingId", b.bookingId()).addKeyValue("transition", code.toString())
                .addKeyValue("trigger", trigger.name()).log("booking moved");
    }
}
