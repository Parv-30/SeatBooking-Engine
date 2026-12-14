package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.BookingTransitions;
import dev.seatflow.booking.app.TriggerData;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Sweep;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.SweepStore;
import dev.seatflow.platform.work.Backoff;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The time triggers of RFC 0002 sections 5.1 and 6.7, every 5 s on every replica: flag lead (B8, or the seat flag in
 * CONFIRMING_SEATS), unknown deadline (B13), unpaid expiry (B9) and reserve deadline (B4); and the bookings of a
 * cancelled show (B9, B12 or B17). Each booking gets its own
 * transaction through {@link BookingTransitions#apply}, which decides again under the row lock, so a booking that
 * moved meanwhile (an event, another replica) is left as the grid says. A booking whose transaction fails is backed off
 * and alerted; the others of the batch go on.
 */
@Component
public class DeadlineSweep {

    private static final Logger LOG = LoggerFactory.getLogger(DeadlineSweep.class);
    /** How long a claim keeps other replicas away from a booking if this one dies while handling it. */
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final int ALERT_AFTER_FAILURES = 3;
    private static final int ALERT_AGAIN_EVERY = 20;

    private final SweepStore sweeps;
    private final BookingTransitions transitions;
    private final TransactionTemplate tx;
    private final SagaAlerts alerts;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final Duration budget;
    private final int batch;
    private final Duration flagLead;
    private final Duration unknownAfter;
    private final Duration unpaidGrace;

    public DeadlineSweep(SweepStore sweeps, BookingTransitions transitions, PlatformTransactionManager transactions,
            SagaAlerts alerts, MeterRegistry meters, @Value("${booking.saga.sweep.enabled:true}") boolean enabled,
            @Value("${booking.sweep.batch:100}") int batch, @Value("${booking.sweep.budget:4s}") Duration budget,
            @Value("${booking.flag-lead:45s}") Duration flagLead,
            @Value("${booking.reserve-hard-cap:15m}") Duration hardCap,
            @Value("${booking.unknown-margin:60s}") Duration unknownMargin,
            @Value("${booking.unpaid-grace:30s}") Duration unpaidGrace) {
        this.sweeps = sweeps;
        this.transitions = transitions;
        this.tx = new TransactionTemplate(transactions);
        this.alerts = alerts;
        this.meters = meters;
        this.enabled = enabled;
        this.batch = batch;
        this.budget = budget;
        this.flagLead = flagLead;
        this.unknownAfter = hardCap.minus(unknownMargin);
        this.unpaidGrace = unpaidGrace;
    }

    @Scheduled(fixedDelayString = "${booking.saga.sweep.interval-ms:5000}",
            initialDelayString = "${booking.saga.sweep.interval-ms:5000}")
    void scheduled() {
        if (enabled) {
            tick();
        }
    }

    /** One pass over every deadline, the most urgent first. @return the bookings handled without a failure */
    public int tick() {
        return run(Sweep.FLAG_LEAD, flagLead) + run(Sweep.UNKNOWN_DEADLINE, unknownAfter)
                + run(Sweep.UNPAID_EXPIRY, unpaidGrace) + run(Sweep.RESERVE_DEADLINE, Duration.ZERO)
                + run(Sweep.SHOW_CANCELLED, Duration.ZERO);
    }

    private int run(Sweep sweep, Duration age) {
        int handled = 0;
        long end = System.nanoTime() + budget.toNanos();
        try {
            List<SweepStore.Due> due;
            do {
                due = sweeps.claim(sweep, age, LEASE, batch);
                for (SweepStore.Due booking : due) {
                    // the log lines, alerts and events of this booking carry its own ids
                    handled += Correlation.with(booking.correlationId(), booking.traceId(), () -> handle(sweep, booking))
                            ? 1 : 0;
                }
            } while (due.size() == batch && System.nanoTime() < end);
        } catch (RuntimeException e) {
            // the database is away: the next tick starts over, and a claim left behind ends with its lease
            LOG.atWarn().addKeyValue("sweep", sweep.name()).addKeyValue("exceptionType", e.getClass().getSimpleName())
                    .log("deadline sweep failed");
        }
        return handled;
    }

    private boolean handle(Sweep sweep, SweepStore.Due due) {
        try {
            tx.executeWithoutResult(s -> {
                apply(sweep, due);
                sweeps.done(due.bookingId(), sweep);
            });
            return true;
        } catch (RuntimeException e) {
            int failures = due.failures() + 1;
            meters.counter("booking_sweep_failures_total", "sweep", sweep.name()).increment();
            LOG.atWarn().addKeyValue("bookingId", due.bookingId()).addKeyValue("sweep", sweep.name())
                    .addKeyValue("failures", failures).addKeyValue("exceptionType", e.getClass().getSimpleName())
                    .log("sweep failed for a booking");
            if (failures == ALERT_AFTER_FAILURES || failures % ALERT_AGAIN_EVERY == 0) {
                alerts.raise("sweep_failing", due.bookingId(), sweep.name());
            }
            sweeps.later(due.bookingId(), sweep, failures,
                    Backoff.CHECKOUT.delay(due.failures(), ThreadLocalRandom.current().nextDouble()));
            return false;
        }
    }

    private void apply(Sweep sweep, SweepStore.Due due) {
        switch (sweep) {
            case FLAG_LEAD -> transitions.apply(due.bookingId(), Trigger.FLAG_LEAD, TriggerData.NONE);
            case UNKNOWN_DEADLINE -> transitions.apply(due.bookingId(), Trigger.UNKNOWN_DEADLINE, TriggerData.NONE);
            case UNPAID_EXPIRY -> transitions.apply(due.bookingId(), Trigger.UNPAID_EXPIRY, TriggerData.NONE);
            case RESERVE_DEADLINE -> {
                // a booking whose reserve never started goes through B2 first, in the same transaction
                if (due.status() == BookingStatus.PENDING) {
                    transitions.apply(due.bookingId(), Trigger.RESERVE_START, TriggerData.NONE);
                }
                transitions.apply(due.bookingId(), Trigger.RESERVE_REJECTED,
                        TriggerData.failure(null, "RESERVE_DEADLINE"));
            }
            case SHOW_CANCELLED -> transitions.apply(due.bookingId(), Trigger.SHOW_CANCELLED, TriggerData.NONE);
            case MISSING_EVENT, REFUND_OBLIGATION -> throw new IllegalArgumentException("not a deadline");
        }
    }
}
