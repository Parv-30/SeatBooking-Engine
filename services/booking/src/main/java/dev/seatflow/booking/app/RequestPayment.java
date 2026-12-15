package dev.seatflow.booking.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.saga.SagaRunner;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.CancelledShowStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The customer's "pay" (RFC 0002 6.4, B5): one transaction with the booking locked stores the card token, schedules
 * {@code START_PAYMENT} and writes {@code PaymentRequested}. A booking has one payment, so once one was requested any
 * further call changes nothing and the caller sees the booking as it is: no second card, also not after a decline.
 * That state, not the client's key, is what makes the endpoint idempotent.
 */
@Service
public class RequestPayment {

    /**
     * The gateway simulator's opaque token, in exactly the format the Ledger accepts: a token it would refuse must
     * not use up the booking's one payment. The prefix keeps a card number from ever being stored, should a client
     * send one by mistake (invariant 11).
     */
    private static final Pattern CARD_TOKEN = Pattern.compile("tok_[A-Za-z0-9]{8,64}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BookingStore bookings;
    private final SagaStore sagas;
    private final CancelledShowStore shows;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final SagaRunner runner;
    private final Duration inlineBudget;

    public RequestPayment(BookingStore bookings, SagaStore sagas, CancelledShowStore shows, OutboxWriter outbox,
            PlatformTransactionManager transactions, SagaRunner runner,
            @Value("${booking.saga.inline-budget:3s}") Duration inlineBudget) {
        this.bookings = bookings;
        this.sagas = sagas;
        this.shows = shows;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.runner = runner;
        this.inlineBudget = inlineBudget;
    }

    /** @throws ApiException 400 for a malformed key or token, 404 for a booking that is not the caller's, 409 */
    public void request(String userId, UUID bookingId, String idempotencyKey, String cardToken) {
        if (!CreateBooking.KEY.matcher(idempotencyKey).matches()) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY");
        }
        if (cardToken == null || !CARD_TOKEN.matcher(cardToken).matches()) {
            throw new ApiException(400, "INVALID_CARD_TOKEN");
        }
        Boolean started = tx.execute(s -> start(userId, bookingId, cardToken));
        if (Boolean.TRUE.equals(started) && !inlineBudget.isZero()) {
            runner.runNow(bookingId, inlineBudget); // one attempt now; the sweep covers any failure
        }
    }

    private boolean start(String userId, UUID bookingId, String cardToken) {
        Booking b = bookings.lock(bookingId).filter(found -> found.userId().equals(userId))
                .orElseThrow(() -> new ApiException(404, "BOOKING_NOT_FOUND"));
        if (b.paymentRequestedAt() != null) {
            return false;
        }
        if (shows.contains(b.showId())) {
            throw new ApiException(409, "SHOW_CANCELLED");
        }
        Code code = BookingMachine.decide(b.status(), Trigger.PAY, b.facts());
        if (!code.isMove()) {
            throw new ApiException(409, "BOOKING_NOT_PAYABLE");
        }
        // the database clock, which the sweeps compare these times with
        Instant now = bookings.dbNow();
        if (b.payBy() == null || !now.isBefore(b.payBy())) {
            throw new ApiException(409, "PAY_BY_EXPIRED");
        }
        Map<String, Object> columns = new HashMap<>();
        columns.put("card_token", cardToken);
        columns.put("payment_requested_at", now);
        if (!bookings.move(b, Trigger.PAY, code, columns)) {
            throw new IllegalStateException("B5 lost under the row lock");
        }
        sagas.schedule(bookingId, Saga.CHECKOUT, Step.START_PAYMENT, null, b.payBy());
        // ids and money only: never the card token
        String payload = JSON.createObjectNode().put("bookingId", bookingId.toString()).put("showId", b.showId())
                .put("amountPaise", b.amountPaise()).toString();
        outbox.add(new EventDraft("PaymentRequested", bookingId.toString(), new Actor(userId, "customer"), null,
                payload), CreateBooking.TOPIC, bookingId.toString());
        return true;
    }
}
