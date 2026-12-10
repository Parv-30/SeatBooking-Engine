package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.BookingTransitions;
import dev.seatflow.booking.app.TriggerData;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Sweep;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.payment.PaymentClient;
import dev.seatflow.booking.payment.PaymentState;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.store.SweepStore;
import dev.seatflow.platform.work.Backoff;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What a lost or late event would have said (RFC 0002 section 6.7), every 5 s on every replica.
 *
 * <ul>
 *   <li>A booking still waiting for its payment's outcome more than 60 s after the request: Payment is asked (outside
 *       any transaction) and the trigger its record stands for is applied. {@code SETTLED} (with its ledger transaction
 *       id) is the settlement, matched again by {@link BookingTransitions#apply}; {@code CAPTURED} escalated as
 *       {@code MISMATCH} is the mismatch; {@code FAILED} and {@code UNKNOWN} are themselves. Everything else, and no
 *       payment or no answer at all, changes nothing: a booking is confirmed only from the matched settled record
 *       (invariant 2) and an unknown outcome is never a failure.</li>
 *   <li>If that leaves the booking {@code COMPENSATING}, a refund the record already shows is applied in the same
 *       transaction: its events were ignored while the booking still waited for the payment.</li>
 *   <li>A booking {@code CONFIRMING_SEATS} for more than 10 s has its confirm step made due for the saga sweep.</li>
 * </ul>
 */
@Component
public class MissingEventSweep {

    private static final Logger LOG = LoggerFactory.getLogger(MissingEventSweep.class);
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final int ALERT_AFTER_FAILURES = 3;
    private static final int ALERT_AGAIN_EVERY = 20;

    private final SweepStore sweeps;
    private final SagaStore sagas;
    private final BookingStore bookings;
    private final BookingTransitions transitions;
    private final PaymentClient payment;
    private final TransactionTemplate tx;
    private final SagaAlerts alerts;
    private final MeterRegistry meters;
    private final boolean enabled;
    /** One Payment call per booking: a slow Payment must not keep a tick running for a whole batch of timeouts. */
    private final Duration budget;
    private final int batch;
    private final Duration after;
    private final Duration recheck;
    private final Duration confirmAfter;

    public MissingEventSweep(SweepStore sweeps, SagaStore sagas, BookingStore bookings, BookingTransitions transitions,
            PaymentClient payment, PlatformTransactionManager transactions, SagaAlerts alerts, MeterRegistry meters,
            @Value("${booking.saga.sweep.enabled:true}") boolean enabled, @Value("${booking.sweep.batch:100}") int batch,
            @Value("${booking.sweep.budget:4s}") Duration budget,
            @Value("${booking.missing-event.after:60s}") Duration after,
            @Value("${booking.missing-event.recheck:10s}") Duration recheck,
            @Value("${booking.confirm-redrive-after:10s}") Duration confirmAfter) {
        this.sweeps = sweeps;
        this.sagas = sagas;
        this.bookings = bookings;
        this.transitions = transitions;
        this.payment = payment;
        this.tx = new TransactionTemplate(transactions);
        this.alerts = alerts;
        this.meters = meters;
        this.enabled = enabled;
        this.batch = batch;
        this.budget = budget;
        this.after = after;
        this.recheck = recheck;
        this.confirmAfter = confirmAfter;
    }

    @Scheduled(fixedDelayString = "${booking.saga.sweep.interval-ms:5000}",
            initialDelayString = "${booking.saga.sweep.interval-ms:5000}")
    void scheduled() {
        if (enabled) {
            tick();
        }
    }

    /** One pass. @return the bookings Payment answered for, plus the confirm steps pulled forward */
    public int tick() {
        int handled = 0;
        try {
            handled = sagas.redriveConfirms(confirmAfter, batch);
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("confirm sweep failed");
        }
        long end = System.nanoTime() + budget.toNanos();
        try {
            List<SweepStore.Due> due;
            do {
                due = sweeps.claim(Sweep.MISSING_EVENT, after, LEASE, batch);
                for (SweepStore.Due booking : due) {
                    if (System.nanoTime() >= end) {
                        // out of time: hand the claim back, the next tick takes it
                        sweeps.later(booking.bookingId(), Sweep.MISSING_EVENT, booking.failures(), Duration.ZERO);
                    } else {
                        handled += Correlation.with(booking.correlationId(), booking.traceId(), () -> handle(booking))
                                ? 1 : 0;
                    }
                }
            } while (due.size() == batch && System.nanoTime() < end);
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("missing-event sweep failed");
        }
        return handled;
    }

    private boolean handle(SweepStore.Due due) {
        UUID id = due.bookingId();
        try {
            Optional<PaymentState> state = payment.byBooking(id);
            state.ifPresent(record -> tx.executeWithoutResult(s -> apply(id, record)));
            // still waiting (no payment yet, or one in flight): ask again, but not on every tick
            sweeps.later(id, Sweep.MISSING_EVENT, 0, recheck);
            return true;
        } catch (RuntimeException e) {
            int failures = due.failures() + 1;
            meters.counter("booking_sweep_failures_total", "sweep", Sweep.MISSING_EVENT.name()).increment();
            LOG.atWarn().addKeyValue("bookingId", id).addKeyValue("failures", failures)
                    .addKeyValue("exceptionType", e.getClass().getSimpleName()).log("missing-event check failed");
            if (failures == ALERT_AFTER_FAILURES || failures % ALERT_AGAIN_EVERY == 0) {
                alerts.raise("sweep_failing", id, Sweep.MISSING_EVENT.name());
            }
            sweeps.later(id, Sweep.MISSING_EVENT, failures,
                    Backoff.CHECKOUT.delay(due.failures(), ThreadLocalRandom.current().nextDouble()));
            return false;
        }
    }

    /** The trigger Payment's record stands for, applied with the booking locked. */
    private void apply(UUID id, PaymentState p) {
        Booking b = bookings.lock(id).orElse(null);
        if (b == null || (b.status() != BookingStatus.AWAITING_PAYMENT && b.status() != BookingStatus.PAYMENT_UNKNOWN)) {
            return; // an event got there first
        }
        switch (p.status()) {
            case "SETTLED" -> {
                if (p.ledgerTransactionId() == null) {
                    alerts.raise("settled_without_ledger_transaction", id, p.paymentId().toString());
                    return;
                }
                // money that is already being returned must not buy seats, whatever else the record says
                transitions.apply(id, Trigger.SETTLED_MATCH, TriggerData.settlement(p.paymentId(), p.amountPaise(),
                        p.currency(), p.refundForced() || p.refund() != null));
            }
            case "CAPTURED" -> {
                if (!"MISMATCH".equals(p.escalationReason())) {
                    return; // captured, not yet posted: nothing is known
                }
                transitions.apply(id, Trigger.SETTLED_BAD, TriggerData.settlement(p.paymentId(),
                        p.postedPaise() != null ? p.postedPaise() : p.amountPaise(),
                        p.postedCurrency() != null ? p.postedCurrency() : p.currency(), false));
            }
            case "FAILED" -> transitions.apply(id, Trigger.PAYMENT_FAILED,
                    TriggerData.failure(p.paymentId(), p.failureCode() != null ? p.failureCode() : "PAYMENT_FAILED"));
            case "UNKNOWN" -> {
                if (b.status() == BookingStatus.AWAITING_PAYMENT) {
                    transitions.apply(id, Trigger.OUTCOME_UNKNOWN, TriggerData.payment(p.paymentId()));
                }
                return;
            }
            default -> {
                return;
            }
        }
        if (p.refund() != null && bookings.lock(id).orElseThrow().status() == BookingStatus.COMPENSATING) {
            refund(id, p);
        }
    }

    /** What the refund's own events said while the booking was still waiting for its payment. */
    private void refund(UUID id, PaymentState p) {
        String status = p.refund().status();
        switch (status) {
            case "SETTLED" -> transitions.apply(id, Trigger.REFUND_SETTLED,
                    TriggerData.refund(p.paymentId(), status, p.refund().amountPaise()));
            // also a refund rejected at creation: the booking stays COMPENSATING until a person resolves it (RFC 5.1)
            case "FAILED_ESCALATED" -> transitions.apply(id, Trigger.REFUND_OTHER,
                    TriggerData.refund(p.paymentId(), status, null));
            case "REQUESTED", "PENDING", "UNKNOWN" -> {
                transitions.apply(id, Trigger.REFUND_CREATED, TriggerData.refund(p.paymentId(), "REQUESTED", null));
                if (!"REQUESTED".equals(status)) {
                    transitions.apply(id, Trigger.REFUND_OTHER, TriggerData.refund(p.paymentId(), status, null));
                }
            }
            default -> alerts.raise("refund_status_unknown", id, "payment reports an unknown refund status");
        }
    }
}
