package dev.seatflow.booking.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.cancel.CancelDecision;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.saga.Correlation;
import dev.seatflow.booking.saga.FailPayment;
import dev.seatflow.booking.saga.SagaAlerts;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.Cancellation;
import dev.seatflow.booking.store.CancelledShowStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.ticket.TicketIssuer;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.inbox.ImpossibleEventException;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The one way a trigger reaches a booking (RFC 0002 section 5.1): consumers, saga steps and sweeps call {@link #apply}.
 * One transaction: the booking row is locked, the machine decides from the persisted facts, and the transition, its
 * saga step, its outbox events (and, for a consumer, the inbox row of the caller's transaction) commit together.
 * Nothing remote is called here.
 */
@Service
public class BookingTransitions {

    private static final Logger LOG = LoggerFactory.getLogger(BookingTransitions.class);
    private static final Actor SYSTEM = new Actor("booking", "system");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BookingStore bookings;
    private final SagaStore sagas;
    private final OutboxWriter outbox;
    private final TicketIssuer tickets;
    private final FailPayment failPayment;
    private final SagaAlerts alerts;
    private final MeterRegistry meters;
    private final CancelDecision cancellations;
    private final CancelledShowStore shows;
    private final Clock clock;
    private final Duration flagLead;

    public BookingTransitions(BookingStore bookings, SagaStore sagas, OutboxWriter outbox, TicketIssuer tickets,
            FailPayment failPayment, SagaAlerts alerts, MeterRegistry meters, CancelDecision cancellations,
            CancelledShowStore shows, Clock clock,
            @Value("${booking.flag-lead:45s}") Duration flagLead) {
        this.bookings = bookings;
        this.sagas = sagas;
        this.outbox = outbox;
        this.tickets = tickets;
        this.failPayment = failPayment;
        this.alerts = alerts;
        this.meters = meters;
        this.cancellations = cancellations;
        this.shows = shows;
        this.clock = clock;
        this.flagLead = flagLead;
    }

    /**
     * @throws ImpossibleEventException for a booking that does not exist, a {@code !} cell, a settlement of another
     *     payment than the booking's, or a ticket conflict; nothing is changed
     */
    @Transactional
    public void apply(UUID bookingId, Trigger trigger, TriggerData data) {
        Booking b = bookings.lock(bookingId)
                .orElseThrow(() -> new ImpossibleEventException(trigger + " for an unknown booking"));
        // a sweep has no request or event: the events written here then carry the booking's own ids. A consumer's ids
        // (the consumed event's, set by the listener) are kept, so one correlation id runs through every hop
        Correlation.with(b.correlationId(), b.traceId(), () -> {
            decideAndApply(b, trigger, data);
            return null;
        });
    }

    /**
     * Writes {@code BookingCompensating} again, with a new event id and {@code reissue}: the refund obligation sweep
     * calls it when Payment shows no sign of the refund this booking is owed. Nothing else changes. The caller holds the
     * booking row lock.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void reissueCompensating(Booking b, String reason) {
        event("BookingCompensating", b, compensatingPayload(b, reason == null ? "REISSUE" : reason).put("reissue", true),
                TriggerData.NONE);
    }

    private void decideAndApply(Booking b, Trigger raised, TriggerData data) {
        Trigger trigger = classify(b, raised, data);
        boolean settlement = trigger == Trigger.SETTLED_MATCH || trigger == Trigger.SETTLED_BAD;
        if (settlement && b.paymentId() != null && data.paymentId() != null && !b.paymentId().equals(data.paymentId())) {
            // invariant 2: only the booking's own payment may settle it
            throw new ImpossibleEventException("settlement of another payment than the booking's");
        }
        Code code = BookingMachine.decide(b.status(), trigger, b.facts());
        switch (code.kind()) {
            case MOVE -> effect(b, trigger, code, data);
            case STALE -> {
                if (settlement) {
                    // RFC 5.1: remembered even when nothing moves, so a late PaymentFailed cannot take B21
                    bookings.markPaymentSettled(b.bookingId(), bookings.dbNow());
                }
                meters.counter("booking_stale_triggers_total", "trigger", trigger.name(), "state", b.status().name())
                        .increment();
            }
            case IMPOSSIBLE -> throw new ImpossibleEventException(trigger + " in " + b.status());
            case MIRROR -> bookings.mirrorRefund(b.bookingId(), data.refundStatus());
            case FLAG -> flag(b, data);
            case CONFLICT, REPLAY -> throw new IllegalArgumentException(trigger + " is an API request, not a trigger");
        }
        if ("FAILED_ESCALATED".equals(data.refundStatus())) {
            alerts.raise("refund_escalated", b.bookingId(), b.status().name());
        }
    }

    /** B6's guard lives here, so no caller can lose it: only the booking's exact amount and currency can confirm. */
    private static Trigger classify(Booking b, Trigger trigger, TriggerData data) {
        if (trigger != Trigger.SETTLED_MATCH) {
            return trigger;
        }
        if (data.amountPaise() == null || data.currency() == null) {
            throw new IllegalArgumentException("a settlement needs its amount and currency");
        }
        boolean matches = data.amountPaise() == b.amountPaise() && data.currency().equals(b.currency())
                && !data.refundForced();
        return matches ? Trigger.SETTLED_MATCH : Trigger.SETTLED_BAD;
    }

    private void effect(Booking b, Trigger trigger, Code code, TriggerData data) {
        switch (code.transition()) {
            case 2 -> move(b, trigger, code, new HashMap<>());
            case 4 -> seatsUnavailable(b, trigger, code, data);
            case 6 -> settled(b, trigger, code, data);
            case 7 -> failPayment.apply(b, data.reason() == null ? "PAYMENT_FAILED" : data.reason(),
                    data.causationId());
            case 8 -> unknown(b, trigger, code, data);
            case 9 -> expired(b, trigger, code, data);
            case 12 -> {
                String why = trigger == Trigger.SHOW_CANCELLED ? "SHOW_CANCELLED" : "SEATS_EXPIRED";
                move(b, trigger, code, ending(why));
                release(b, why);
                compensating(b, why, true, data);
            }
            case 13 -> {
                move(b, trigger, code, ending("UNKNOWN_DEADLINE"));
                release(b, "UNKNOWN_DEADLINE");
                compensating(b, "UNKNOWN_DEADLINE", true, data);
            }
            case 14 -> confirmed(b, trigger, code, data);
            case 15 -> {
                move(b, trigger, code, ending("RESERVATION_LOST"));
                sagas.finish(b.bookingId(), Step.CONFIRM_SEATS);
                compensating(b, "RESERVATION_LOST", true, data);
            }
            case 16 -> mismatched(b, trigger, code, data);
            case 17 -> showCancelled(b, trigger, code);
            case 19 -> {
                Map<String, Object> columns = new HashMap<>();
                columns.put("card_token", null);
                move(b, trigger, code, columns);
                event("BookingCancelled", b, payload(b), data);
            }
            case 20 -> move(b, trigger, code, new HashMap<>(Map.of("refund_status", "REQUESTED")));
            case 21 -> {
                String reason = data.reason() == null ? "PAYMENT_FAILED" : data.reason();
                move(b, trigger, code, ending(reason));
                failedEvent(b, code, reason, data);
            }
            case 22 -> refunded(b, trigger, code, data);
            // B3 and B5 belong to their step and request
            default -> throw new IllegalStateException("no effect for B" + code.transition() + " here");
        }
    }

    /** B4 raised by Seat expiring rows of a booking that was still reserving. */
    private void seatsUnavailable(Booking b, Trigger trigger, Code code, TriggerData data) {
        String reason = trigger == Trigger.SEATS_EXPIRED ? "SEATS_EXPIRED"
                : data.reason() == null ? "RESERVE_FAILED" : data.reason();
        move(b, trigger, code, ending(reason));
        // without versions there is nothing Booking can name; a reserve still in flight releases what it gets
        if (!bookings.ownershipVersions(b.bookingId()).isEmpty()) {
            release(b, "RESERVE_FAILED");
        }
        failedEvent(b, code, reason, data);
    }

    /** B6: the money is posted and matches; confirm the seats. The flag keeps them while that is pending. */
    private void settled(Booking b, Trigger trigger, Code code, TriggerData data) {
        Instant now = bookings.dbNow();
        boolean flagNow = b.seatFlaggedAt() == null && b.reservedUntil() != null
                && !now.isBefore(b.reservedUntil().minus(flagLead));
        Map<String, Object> columns = settlementColumns(data, now);
        if (flagNow) {
            columns.put("seat_flagged_at", now);
        }
        move(b, trigger, code, columns);
        sagas.schedule(b.bookingId(), Saga.CHECKOUT, Step.CONFIRM_SEATS, null,
                b.reservedUntil() != null ? b.reservedUntil() : now.plus(CreateBooking.RESERVE_WINDOW));
        if (flagNow) {
            event("PaymentUnknown", b, payload(b), data);
        }
    }

    /** B8. */
    private void unknown(Booking b, Trigger trigger, Code code, TriggerData data) {
        Map<String, Object> columns = new HashMap<>();
        columns.put("seat_flagged_at", bookings.dbNow());
        move(b, trigger, code, columns);
        if (b.seatFlaggedAt() == null) {
            event("PaymentUnknown", b, payload(b), data);
        }
    }

    /** The FLAG cell: a confirm still pending near the end of the reservation keeps its seats (once). */
    private void flag(Booking b, TriggerData data) {
        if (bookings.flagSeats(b.bookingId(), bookings.dbNow())) {
            event("PaymentUnknown", b, payload(b), data);
        }
    }

    /** B9: nobody asked to pay and the seats are gone, or about to be. */
    private void expired(Booking b, Trigger trigger, Code code, TriggerData data) {
        String reason = switch (trigger) {
            case SEATS_EXPIRED -> "SEATS_EXPIRED";
            case SHOW_CANCELLED -> "SHOW_CANCELLED";
            default -> "UNPAID_EXPIRY";
        };
        move(b, trigger, code, ending(reason));
        release(b, "UNPAID_EXPIRY");
        event("BookingExpired", b, payload(b).put("reason", reason), data);
    }

    /**
     * B17 for a cancelled show: the whole amount goes back with no fee, whatever the refund slabs say and however close
     * the show is. The customer's own cancel is the other way into B17.
     */
    private void showCancelled(Booking b, Trigger trigger, Code code) {
        UUID policy = bookings.policyTerms(b.bookingId()).orElseThrow().policyId();
        cancellations.record(b, trigger, code, new Cancellation("SHOW_CANCELLED", "show-cancelled:" + b.showId(),
                100, b.amountPaise(), 0, policy.toString()), SYSTEM,
                shows.eventId(b.showId()).map(UUID::toString).orElse(null), bookings.dbNow());
    }

    /**
     * B14: the seats are CONFIRMED in Seat. Booking status, tickets and both events commit together, so a booking is
     * never CONFIRMED without tickets. No {@code PaymentResolved}: {@code BookingConfirmed} clears the seat flag.
     */
    private void confirmed(Booking b, Trigger trigger, Code code, TriggerData data) {
        move(b, trigger, code, new HashMap<>());
        List<UUID> issued;
        try {
            issued = tickets.issue(b);
        } catch (DuplicateKeyException conflict) {
            alerts.raise("ticket_conflict", b.bookingId(), "a seat already has a live ticket of another booking");
            throw new TicketConflictException(b.bookingId());
        }
        sagas.finish(b.bookingId(), Step.CONFIRM_SEATS);
        ObjectNode confirmed = payload(b).put("amountPaise", b.amountPaise());
        if (b.paymentId() != null) {
            confirmed.put("paymentId", b.paymentId().toString());
        }
        event("BookingConfirmed", b, confirmed, data);
        // ticket ids only: a ticket token is computed on demand and is never part of an event
        ObjectNode ticketsIssued = payload(b);
        var ids = ticketsIssued.putArray("ticketIds");
        issued.forEach(id -> ids.add(id.toString()));
        event("TicketsIssued", b, ticketsIssued, data);
    }

    /** B16: money moved that cannot buy these seats; Payment returns all of it. */
    private void mismatched(Booking b, Trigger trigger, Code code, TriggerData data) {
        boolean inCheckout = b.status() == BookingStatus.AWAITING_PAYMENT || b.status() == BookingStatus.PAYMENT_UNKNOWN;
        String reason = inCheckout ? "PAYMENT_MISMATCH" : "LATE_SETTLEMENT";
        Map<String, Object> columns = settlementColumns(data, bookings.dbNow());
        columns.put("status_reason", reason);
        move(b, trigger, code, columns);
        if (inCheckout) {
            release(b, "PAYMENT_MISMATCH");
        }
        // a booking that already ended gave up its flag when it ended
        compensating(b, reason, inCheckout, data);
        alerts.raise("payment_mismatch", b.bookingId(), reason + " from " + b.status());
    }

    /** B22. */
    private void refunded(Booking b, Trigger trigger, Code code, TriggerData data) {
        if (data.refundedPaise() == null) {
            throw new IllegalArgumentException("a settled refund needs its amount");
        }
        move(b, trigger, code, new HashMap<>(Map.of("refund_status", "SETTLED")));
        event("BookingRefunded", b, JSON.createObjectNode().put("bookingId", b.bookingId().toString())
                .put("refundedPaise", data.refundedPaise()), data);
    }

    private static Map<String, Object> settlementColumns(TriggerData data, Instant now) {
        Map<String, Object> columns = new HashMap<>();
        columns.put("payment_id", data.paymentId());
        columns.put("payment_settled_at", now);
        columns.put("card_token", null);
        return columns;
    }

    /** The columns of a booking leaving checkout: why, and no card token any more. */
    private static Map<String, Object> ending(String reason) {
        Map<String, Object> columns = new HashMap<>();
        columns.put("status_reason", reason);
        columns.put("card_token", null);
        return columns;
    }

    private void move(Booking b, Trigger trigger, Code code, Map<String, Object> columns) {
        if (!bookings.move(b, trigger, code, columns)) {
            throw new IllegalStateException(code + " lost under the row lock");
        }
        LOG.atInfo().addKeyValue("bookingId", b.bookingId()).addKeyValue("transition", code.toString())
                .addKeyValue("trigger", trigger.name()).log("booking moved");
    }

    private void release(Booking b, String reason) {
        sagas.schedule(b.bookingId(), Saga.CHECKOUT, Step.RELEASE_SEATS, reason,
                clock.instant().plus(CreateBooking.RESERVE_WINDOW));
    }

    private void compensating(Booking b, String reason, boolean resolveFlag, TriggerData data) {
        if (resolveFlag && b.seatFlaggedAt() != null) {
            event("PaymentResolved", b, payload(b).put("resolution", "ABANDONED"), data);
        }
        event("BookingCompensating", b, compensatingPayload(b, reason), data);
    }

    private static ObjectNode compensatingPayload(Booking b, String reason) {
        return payload(b).put("reason", reason).put("amountPaise", b.amountPaise()).put("currency", b.currency());
    }

    private void failedEvent(Booking b, Code code, String reason, TriggerData data) {
        event("BookingFailed", b, payload(b).put("status", BookingMachine.target(code.transition()).name())
                .put("reason", reason), data);
    }

    private static ObjectNode payload(Booking b) {
        return JSON.createObjectNode().put("bookingId", b.bookingId().toString()).put("showId", b.showId());
    }

    /** {@code causationId} is the consumed event's id; without one (a step or a sweep) it is the correlation id. */
    private void event(String type, Booking b, ObjectNode payload, TriggerData data) {
        String id = b.bookingId().toString();
        outbox.add(new EventDraft(type, id, SYSTEM, data.causationId(), payload.toString()), CreateBooking.TOPIC, id);
    }
}
