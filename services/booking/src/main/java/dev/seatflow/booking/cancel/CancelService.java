package dev.seatflow.booking.cancel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.policy.PolicySnapshot;
import dev.seatflow.booking.saga.SagaRunner;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.Cancellation;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.ticket.TicketStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The customer's cancel of a whole booking (RFC 0002 7.2, "save, then free"). The decision is one transaction with the
 * booking locked: tickets {@code VOID}, the {@code cancellation} document, {@code CANCELLATION_PENDING} (B17), the seat
 * release step, {@code CancellationDecided} and {@code RefundRequested}. The release follows at once and the refund runs
 * on its own; neither waits for the other. The amount is computed here from the booking's policy snapshot and the
 * database clock: the client only says what it was shown, and a difference refuses the cancel.
 */
@Service
public class CancelService {

    public static final String TRIGGER_CUSTOMER = "CUSTOMER";
    static final String RELEASE_REASON = "CANCELLED";
    private static final Logger LOG = LoggerFactory.getLogger(CancelService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BookingStore bookings;
    private final TicketStore tickets;
    private final SagaStore sagas;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final SagaRunner runner;
    private final Duration inlineBudget;

    public CancelService(BookingStore bookings, TicketStore tickets, SagaStore sagas, OutboxWriter outbox,
            PlatformTransactionManager transactions, SagaRunner runner,
            @Value("${booking.saga.inline-budget:3s}") Duration inlineBudget) {
        this.bookings = bookings;
        this.tickets = tickets;
        this.sagas = sagas;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.runner = runner;
        this.inlineBudget = inlineBudget;
    }

    /** @throws ApiException 404 for a booking that is not the caller's, 409 {@code NOT_CANCELLABLE} unless confirmed */
    public Quote quote(String userId, UUID bookingId) {
        Booking b = own(bookings.find(bookingId).orElse(null), userId);
        if (b.status() != BookingStatus.CONFIRMED) {
            throw new ApiException(409, "NOT_CANCELLABLE");
        }
        return quoteNow(b, bookings.dbNow());
    }

    /**
     * Cancels the booking, or replays the decision already made with this key.
     *
     * @throws ApiException 400 for a malformed key or amount, 404 for a booking that is not the caller's, 409
     *     {@code NOT_CANCELLABLE} or {@code QUOTE_CHANGED}
     */
    public void cancel(String userId, UUID bookingId, String idempotencyKey, long expectedRefundPaise) {
        if (!CreateBooking.KEY.matcher(idempotencyKey).matches()) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY");
        }
        Boolean decided = tx.execute(s -> decide(userId, bookingId, idempotencyKey, expectedRefundPaise));
        if (Boolean.TRUE.equals(decided) && !inlineBudget.isZero()) {
            runner.runNow(bookingId, inlineBudget); // one attempt now; the sweep covers any failure
        }
    }

    /** @return true when this call made the decision, false for a replay */
    private boolean decide(String userId, UUID bookingId, String key, long expected) {
        Booking b = own(bookings.lock(bookingId).orElse(null), userId);
        Code code = BookingMachine.decide(b.status(), Trigger.CUSTOMER_CANCEL, b.facts());
        if (code.kind() == Code.Kind.REPLAY
                && bookings.cancellation(bookingId).map(c -> key.equals(c.idempotencyKey())).orElse(false)) {
            return false;
        }
        if (!code.isMove()) {
            throw new ApiException(409, "NOT_CANCELLABLE");
        }
        Instant now = bookings.dbNow();
        Quote quote = quoteNow(b, now);
        if (!quote.cancellable()) {
            throw new ApiException(409, "NOT_CANCELLABLE");
        }
        if (quote.refundPaise() != expected) {
            throw new ApiException(409, "QUOTE_CHANGED");
        }
        UUID policyId = terms(bookingId).policyId();
        Cancellation decision = new Cancellation(TRIGGER_CUSTOMER, key, quote.percent(), quote.refundPaise(),
                quote.feePaise(), policyId.toString());
        ObjectNode document = JSON.createObjectNode().put("trigger", decision.trigger()).put("idempotencyKey", key)
                .put("slabPercent", decision.slabPercent())
                .put(BookingStore.CANCELLATION_REFUND_KEY, decision.refundPaise())
                .put(BookingStore.CANCELLATION_FEE_KEY, decision.feePaise()).put("policyId", decision.policyId())
                .put("actorId", userId).put("decidedAt", now.toString());
        tickets.voidAll(bookingId);
        Map<String, Object> columns = new java.util.HashMap<>();
        columns.put("cancellation", document.toString());
        columns.put("refund_status", "REQUESTED");
        columns.put("card_token", null);
        if (!bookings.move(b, Trigger.CUSTOMER_CANCEL, code, columns)) {
            throw new IllegalStateException("B17 lost under the row lock");
        }
        sagas.schedule(bookingId, Saga.CANCEL, Step.RELEASE_SEATS, RELEASE_REASON,
                now.plus(CreateBooking.RESERVE_WINDOW));
        Actor customer = new Actor(userId, "customer");
        String id = bookingId.toString();
        ObjectNode decided = JSON.createObjectNode().put("bookingId", id).put("showId", b.showId())
                .put("slabPercent", decision.slabPercent()).put("refundPaise", decision.refundPaise())
                .put("feePaise", decision.feePaise()).put("trigger", decision.trigger())
                .put("policyId", decision.policyId());
        outbox.add(new EventDraft("CancellationDecided", id, customer, null, decided.toString()), CreateBooking.TOPIC, id);
        outbox.add(new EventDraft("RefundRequested", id, customer, null, refundRequest(bookingId, decision).toString()),
                CreateBooking.TOPIC, id);
        LOG.atInfo().addKeyValue("bookingId", bookingId).addKeyValue("transition", code.toString())
                .addKeyValue("trigger", Trigger.CUSTOMER_CANCEL.name()).log("booking moved");
        return true;
    }

    /** The {@code RefundRequested} payload of a recorded decision, as Payment reads it (also for a re-issue). */
    public static ObjectNode refundRequest(UUID bookingId, Cancellation decision) {
        return JSON.createObjectNode().put("bookingId", bookingId.toString())
                .put("amountPaise", decision.refundPaise()).put("slabPercent", decision.slabPercent())
                .put("feePaise", decision.feePaise()).put("policyId", decision.policyId())
                .put("trigger", decision.trigger());
    }

    private static Booking own(Booking b, String userId) {
        if (b == null || !b.userId().equals(userId)) {
            throw new ApiException(404, "BOOKING_NOT_FOUND");
        }
        return b;
    }

    private Quote quoteNow(Booking b, Instant now) {
        return RefundCalculator.quote(terms(b.bookingId()), b.amountPaise(), b.showStartsAt(), now);
    }

    /** The policy snapshot stored on the booking: never the policy that is active today. */
    private PolicySnapshot terms(UUID bookingId) {
        BookingStore.PolicyTerms stored = bookings.policyTerms(bookingId)
                .orElseThrow(() -> new IllegalStateException("booking without a policy snapshot"));
        try {
            List<PolicySnapshot.Slab> slabs = new ArrayList<>();
            for (var slab : JSON.readTree(stored.slabsJson())) {
                slabs.add(new PolicySnapshot.Slab(slab.required("minSeconds").asLong(),
                        slab.required("inclusive").asBoolean(), slab.required("percent").asInt()));
            }
            return new PolicySnapshot(stored.policyId(), stored.version(), slabs);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable policy snapshot", e);
        }
    }
}
