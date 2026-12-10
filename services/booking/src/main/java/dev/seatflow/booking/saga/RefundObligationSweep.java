package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.BookingTransitions;
import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.app.TriggerData;
import dev.seatflow.booking.cancel.CancelService;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Sweep;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.payment.PaymentClient;
import dev.seatflow.booking.payment.PaymentState;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingDetail;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.Cancellation;
import dev.seatflow.booking.store.SweepStore;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Money that is owed back must not depend on one event arriving (RFC 0002 6.7), every 5 s on every replica. A booking
 * {@code COMPENSATING} or {@code REFUND_PENDING}, or cancelled with a refund not yet settled, and untouched for 60 s:
 * Payment is asked (outside any transaction) and, with the booking locked,
 *
 * <ul>
 *   <li>a refund the record shows is applied (also one whose events came while the booking still waited for its
 *       payment, such as a refund that overtook {@code PaymentMismatched});</li>
 *   <li>a payment that {@code FAILED} while compensating took nothing (B21);</li>
 *   <li>otherwise Payment has no refund for a booking that is owed one, so the request is written again:
 *       {@code BookingCompensating}, or {@code RefundRequested} from the recorded decision, with a new event id and
 *       {@code reissue}. Payment keeps one refund per booking, so asking twice never pays twice.</li>
 * </ul>
 *
 * No answer is never "no refund": nothing is written then. An unchanged booking is looked at less and less often, up to
 * every 5 minutes.
 */
@Component
public class RefundObligationSweep {

    private static final Logger LOG = LoggerFactory.getLogger(RefundObligationSweep.class);
    private static final Actor SYSTEM = new Actor("booking", "system");
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final int ALERT_AFTER_FAILURES = 3;
    private static final int ALERT_AGAIN_EVERY = 20;

    private final SweepStore sweeps;
    private final BookingStore bookings;
    private final BookingTransitions transitions;
    private final PaymentClient payment;
    private final RefundRecord refunds;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final SagaAlerts alerts;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final int batch;
    private final Duration budget;
    private final Duration after;
    private final Duration maxBackoff;

    public RefundObligationSweep(SweepStore sweeps, BookingStore bookings, BookingTransitions transitions,
            PaymentClient payment, RefundRecord refunds, OutboxWriter outbox, PlatformTransactionManager transactions,
            SagaAlerts alerts, MeterRegistry meters, @Value("${booking.saga.sweep.enabled:true}") boolean enabled,
            @Value("${booking.sweep.batch:100}") int batch, @Value("${booking.sweep.budget:4s}") Duration budget,
            @Value("${booking.refund-obligation.after:60s}") Duration after,
            @Value("${booking.refund-obligation.max-backoff:5m}") Duration maxBackoff) {
        this.sweeps = sweeps;
        this.bookings = bookings;
        this.transitions = transitions;
        this.payment = payment;
        this.refunds = refunds;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.alerts = alerts;
        this.meters = meters;
        this.enabled = enabled;
        this.batch = batch;
        this.budget = budget;
        this.after = after;
        this.maxBackoff = maxBackoff;
    }

    @Scheduled(fixedDelayString = "${booking.saga.sweep.interval-ms:5000}",
            initialDelayString = "${booking.saga.sweep.interval-ms:5000}")
    void scheduled() {
        if (enabled) {
            tick();
        }
    }

    /** One pass. @return the bookings Payment answered for */
    public int tick() {
        int handled = 0;
        long end = System.nanoTime() + budget.toNanos();
        try {
            List<SweepStore.Due> due;
            do {
                due = sweeps.claim(Sweep.REFUND_OBLIGATION, after, LEASE, batch);
                for (SweepStore.Due booking : due) {
                    if (System.nanoTime() >= end) {
                        sweeps.handBack(booking, Sweep.REFUND_OBLIGATION); // out of time: first in line next tick
                    } else {
                        handled += Correlation.with(booking.correlationId(), booking.traceId(), () -> handle(booking))
                                ? 1 : 0;
                    }
                }
            } while (due.size() == batch && System.nanoTime() < end);
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("refund obligation sweep failed");
        }
        return handled;
    }

    private boolean handle(SweepStore.Due due) {
        UUID id = due.bookingId();
        try {
            Optional<PaymentState> record = payment.byBooking(id);
            // what was written and when to look again commit together
            tx.executeWithoutResult(s -> {
                if (apply(id, record.orElse(null))) {
                    sweeps.laterByAge(id, Sweep.REFUND_OBLIGATION, 0, after, maxBackoff);
                } else {
                    sweeps.done(id, Sweep.REFUND_OBLIGATION);
                }
            });
            return true;
        } catch (RuntimeException e) {
            int failures = due.failures() + 1;
            meters.counter("booking_sweep_failures_total", "sweep", Sweep.REFUND_OBLIGATION.name()).increment();
            LOG.atWarn().addKeyValue("bookingId", id).addKeyValue("failures", failures)
                    .addKeyValue("exceptionType", e.getClass().getSimpleName()).log("refund obligation check failed");
            if (failures == ALERT_AFTER_FAILURES || failures % ALERT_AGAIN_EVERY == 0) {
                alerts.raise("sweep_failing", id, Sweep.REFUND_OBLIGATION.name());
            }
            sweeps.laterByAge(id, Sweep.REFUND_OBLIGATION, failures, after, maxBackoff);
            return false;
        }
    }

    /** @param p Payment's record, or null when it has none. @return whether the booking is still owed a look */
    private boolean apply(UUID id, PaymentState p) {
        Booking b = bookings.lock(id).orElse(null);
        if (b == null) {
            return false;
        }
        switch (b.status()) {
            case COMPENSATING, REFUND_PENDING -> compensation(b, p);
            case CANCELLATION_PENDING, CANCELLED -> cancellation(b, p);
            default -> {
                return false; // an event got there first
            }
        }
        BookingDetail now = bookings.detail(id).orElseThrow();
        BookingStatus after = BookingStatus.valueOf(now.status());
        return after == BookingStatus.COMPENSATING || after == BookingStatus.REFUND_PENDING
                || (after == BookingStatus.CANCELLATION_PENDING || after == BookingStatus.CANCELLED)
                        && !"SETTLED".equals(now.refundStatus());
    }

    private void compensation(Booking b, PaymentState p) {
        if (p != null && p.refund() != null) {
            refunds.apply(b.bookingId(), p);
            return;
        }
        if (p != null && "FAILED".equals(p.status())) {
            transitions.apply(b.bookingId(), Trigger.PAYMENT_FAILED, TriggerData.failure(p.paymentId(),
                    p.failureCode() != null ? p.failureCode() : "PAYMENT_FAILED"));
            // the grid ignores this once a settlement or a refund was recorded: that contradiction needs a person
            if (b.paymentSettledAt() != null || b.status() == BookingStatus.REFUND_PENDING) {
                alerts.raise("refund_owed_but_payment_failed", b.bookingId(), b.status().name());
            }
            return;
        }
        String reason = bookings.detail(b.bookingId()).map(BookingDetail::statusReason).orElse(null);
        transitions.reissueCompensating(b, reason);
        reissued(b, "BookingCompensating");
    }

    private void cancellation(Booking b, PaymentState p) {
        Cancellation decision = bookings.cancellation(b.bookingId()).orElseThrow();
        if (p != null && p.refund() != null) {
            if (p.refund().amountPaise() != decision.refundPaise()) {
                alerts.raise("refund_amount_mismatch", b.bookingId(), "decided " + decision.refundPaise()
                        + ", Payment has " + p.refund().amountPaise());
            }
            refunds.apply(b.bookingId(), p);
            return;
        }
        if (p == null || !"SETTLED".equals(p.status())) {
            // a confirmed booking had a settled payment; Payment would only dead-letter a request without one
            alerts.raise("refund_without_settled_payment", b.bookingId(), p == null ? "NO_PAYMENT" : p.status());
            return;
        }
        String id = b.bookingId().toString();
        outbox.add(new EventDraft("RefundRequested", id, SYSTEM, null,
                CancelService.refundRequest(b.bookingId(), decision).put("reissue", true).toString()),
                CreateBooking.TOPIC, id);
        reissued(b, "RefundRequested");
    }

    private void reissued(Booking b, String type) {
        meters.counter("booking_refund_reissues_total", "type", type).increment();
        LOG.atWarn().addKeyValue("bookingId", b.bookingId()).addKeyValue("type", type)
                .addKeyValue("status", b.status().name()).log("refund request written again");
    }
}
