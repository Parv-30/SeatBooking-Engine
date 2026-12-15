package dev.seatflow.booking.cancel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.policy.PolicySnapshot;
import dev.seatflow.booking.saga.SagaRunner;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.Cancellation;
import dev.seatflow.booking.store.CancelledShowStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The customer's cancel of a whole booking (RFC 0002 7.2, "save, then free"). The decision is one transaction with the
 * booking locked, written by {@link CancelDecision} (B17). The release follows at once and the refund runs
 * on its own; neither waits for the other. The amount is computed here from the booking's policy snapshot and the
 * database clock: the client only says what it was shown, and a difference refuses the cancel.
 */
@Service
public class CancelService {

    public static final String TRIGGER_CUSTOMER = "CUSTOMER";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BookingStore bookings;
    private final CancelDecision decisions;
    private final CancelledShowStore shows;
    private final TransactionTemplate tx;
    private final SagaRunner runner;
    private final Duration inlineBudget;

    public CancelService(BookingStore bookings, CancelDecision decisions, CancelledShowStore shows,
            PlatformTransactionManager transactions, SagaRunner runner,
            @Value("${booking.saga.inline-budget:3s}") Duration inlineBudget) {
        this.bookings = bookings;
        this.decisions = decisions;
        this.shows = shows;
        this.tx = new TransactionTemplate(transactions);
        this.runner = runner;
        this.inlineBudget = inlineBudget;
    }

    /**
     * @throws ApiException 404 for a booking that is not the caller's, 409 {@code SHOW_CANCELLED}, or
     *     {@code NOT_CANCELLABLE} unless confirmed
     */
    public Quote quote(String userId, UUID bookingId) {
        Booking b = own(bookings.find(bookingId).orElse(null), userId);
        requireShowOn(b);
        if (b.status() != BookingStatus.CONFIRMED) {
            throw new ApiException(409, "NOT_CANCELLABLE");
        }
        return quoteNow(b, bookings.dbNow());
    }

    /**
     * Cancels the booking, or replays the decision already made with this key.
     *
     * @throws ApiException 400 for a malformed key or amount, 404 for a booking that is not the caller's, 409
     *     {@code NOT_CANCELLABLE}, {@code QUOTE_CHANGED} or {@code SHOW_CANCELLED}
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
        // nobody pays a fee for a show that is off: the sweep refunds it in full
        requireShowOn(b);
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
        decisions.record(b, Trigger.CUSTOMER_CANCEL, code, decision, new Actor(userId, "customer"), null, now);
        return true;
    }

    /** The {@code RefundRequested} payload of a recorded decision, as Payment reads it (also for a re-issue). */
    public static ObjectNode refundRequest(UUID bookingId, Cancellation decision) {
        return JSON.createObjectNode().put("bookingId", bookingId.toString())
                .put("amountPaise", decision.refundPaise()).put("slabPercent", decision.slabPercent())
                .put("feePaise", decision.feePaise()).put("policyId", decision.policyId())
                .put("trigger", decision.trigger());
    }

    private void requireShowOn(Booking b) {
        if (shows.contains(b.showId())) {
            throw new ApiException(409, "SHOW_CANCELLED");
        }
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
