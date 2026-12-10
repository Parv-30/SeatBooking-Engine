package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.BookingTransitions;
import dev.seatflow.booking.app.TriggerData;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.payment.CreateAnswer;
import dev.seatflow.booking.payment.PaymentClient;
import dev.seatflow.booking.payment.PaymentCommand;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.platform.web.CorrelationFilter;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The {@code START_PAYMENT} step (RFC 0002 6.4): ask Payment, outside any transaction, to create the booking's one
 * payment, then record the answer.
 *
 * <ul>
 *   <li>{@code Accepted}: {@code payment_id} stored and the card token nulled; the step is done. The booking stays
 *       where it is: only Payment's events move it. A replay after {@code pay_by} lands here too (F30).</li>
 *   <li>{@code NoPayment}: B7 if the booking is still {@code AWAITING_PAYMENT} or {@code PAYMENT_UNKNOWN}, B21 if it
 *       is already {@code COMPENSATING}.</li>
 *   <li>{@code Retry}: back-off and an alert, nothing changes. The step never decides by its own clock that no payment
 *       exists; the booking deadlines (B8, B13) bound the retries.</li>
 * </ul>
 */
@Component
public class StartPaymentStep implements SagaStepHandler {

    private record Work(Booking booking, String cardToken) {
        @Override
        public String toString() {
            return "Work[bookingId=" + booking.bookingId() + "]";
        }
    }

    private final BookingStore bookings;
    private final SagaStore sagas;
    private final PaymentClient payment;
    private final FailPayment failPayment;
    private final BookingTransitions transitions;
    private final TransactionTemplate tx;
    private final SagaAlerts alerts;

    public StartPaymentStep(BookingStore bookings, SagaStore sagas, PaymentClient payment, FailPayment failPayment,
            BookingTransitions transitions, PlatformTransactionManager transactions, SagaAlerts alerts) {
        this.bookings = bookings;
        this.sagas = sagas;
        this.payment = payment;
        this.failPayment = failPayment;
        this.transitions = transitions;
        this.tx = new TransactionTemplate(transactions);
        this.alerts = alerts;
    }

    @Override
    public Step step() {
        return Step.START_PAYMENT;
    }

    @Override
    public StepOutcome run(UUID bookingId) {
        String owner = SagaRunner.currentOwner();
        Work work = tx.execute(s -> start(bookingId));
        if (work == null) {
            return new StepOutcome.Done(); // gone, or past checkout: nothing may be charged any more
        }
        Booking b = work.booking();
        if (work.cardToken() == null) {
            // the token is only nulled together with this step's end, so this is a bug or a hand edit
            return b.paymentId() != null ? new StepOutcome.Done() : new StepOutcome.Stuck("NO_CARD_TOKEN");
        }
        CreateAnswer answer = create(b, work.cardToken());
        return switch (answer) {
            case CreateAnswer.Accepted accepted -> tx.execute(s -> {
                // a fact about the payment, true whoever holds the step now
                bookings.lock(bookingId).orElseThrow();
                bookings.recordPaymentAccepted(bookingId, accepted.paymentId());
                sagas.done(bookingId, Step.START_PAYMENT, owner);
                return new StepOutcome.Done();
            });
            case CreateAnswer.NoPayment none -> tx.execute(s -> {
                Booking locked = bookings.lock(bookingId).orElseThrow();
                boolean mine = sagas.done(bookingId, Step.START_PAYMENT, owner);
                if (locked.status() == BookingStatus.COMPENSATING) {
                    // B21: a fact about the payment, true even though compensation replaced this step
                    transitions.apply(bookingId, Trigger.PAYMENT_FAILED, TriggerData.failure(null, none.code()));
                    bookings.clearCardToken(bookingId);
                } else if (!mine) {
                    s.setRollbackOnly(); // another worker holds this step
                } else if (inCheckout(locked.status())) {
                    failPayment.apply(locked, none.code(), null);
                } else {
                    bookings.clearCardToken(bookingId);
                }
                return new StepOutcome.Done();
            });
            case CreateAnswer.Retry retry -> {
                alerts.raise("payment_create_retry", bookingId, retry.code());
                yield new StepOutcome.Retry(retry.code());
            }
        };
    }

    /** What to send, read with the booking locked; null when the booking is not waiting for a payment. */
    private Work start(UUID bookingId) {
        Booking b = bookings.lock(bookingId).orElse(null);
        if (b == null) {
            return null;
        }
        if (!inCheckout(b.status()) || b.paymentRequestedAt() == null) {
            bookings.clearCardToken(bookingId);
            return null;
        }
        return new Work(b, bookings.cardToken(bookingId).orElse(null));
    }

    private static boolean inCheckout(BookingStatus status) {
        return status == BookingStatus.AWAITING_PAYMENT || status == BookingStatus.PAYMENT_UNKNOWN;
    }

    /** The sweep has no request: the call carries the booking's own correlation and trace ids. */
    private CreateAnswer create(Booking b, String cardToken) {
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        String traceId = MDC.get(CorrelationFilter.TRACE_ID);
        MDC.put(CorrelationFilter.CORRELATION_ID, b.correlationId());
        MDC.put(CorrelationFilter.TRACE_ID, b.traceId());
        try {
            return payment.createPayment(new PaymentCommand(b.bookingId(), b.userId(), b.amountPaise(), b.currency(),
                    cardToken, b.payBy()));
        } finally {
            restore(CorrelationFilter.CORRELATION_ID, correlationId);
            restore(CorrelationFilter.TRACE_ID, traceId);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
