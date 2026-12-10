package dev.seatflow.booking.saga;

import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.store.SagaStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The due-steps sweep (RFC 0002 section 6.7), every 5 s on every replica: first it marks steps more than 5 minutes past
 * their deadline STUCK (counted in {@code saga_stuck{step}}, the booking untouched, the step still retried), then it
 * claims due steps with {@code SKIP LOCKED} leases and runs them. A step stopped for a person (a stale or buggy
 * release) has no retry time and is not claimed.
 */
@Component
public class SagaSweep {

    static final Duration STUCK_GRACE = Duration.ofMinutes(5);
    /**
     * Steps claimed at once. They run one after another under one 30 s lease; a step is bounded by its Seat or Payment call
     * (about 3.5 s) plus a few database round trips, so keep {@code BATCH x worst step <= lease / 2}.
     */
    static final int BATCH = 2;
    private static final Logger LOG = LoggerFactory.getLogger(SagaSweep.class);

    private final SagaStore sagas;
    private final SagaRunner runner;
    private final SagaAlerts alerts;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final Duration stuckAlertEvery;
    private final java.util.Map<Step, java.util.concurrent.atomic.AtomicLong> stuckNow = new java.util.EnumMap<>(Step.class);
    private java.time.Instant lastStuckAlert = java.time.Instant.MIN;

    public SagaSweep(SagaStore sagas, SagaRunner runner, SagaAlerts alerts, MeterRegistry meters,
            @Value("${booking.saga.sweep.enabled:true}") boolean enabled,
            @Value("${booking.saga.stuck-alert-interval:5m}") Duration stuckAlertEvery) {
        this.sagas = sagas;
        this.runner = runner;
        this.alerts = alerts;
        this.meters = meters;
        this.enabled = enabled;
        this.stuckAlertEvery = stuckAlertEvery;
        for (Step step : Step.values()) {
            java.util.concurrent.atomic.AtomicLong value = new java.util.concurrent.atomic.AtomicLong();
            stuckNow.put(step, value);
            meters.gauge("saga_stuck_current", io.micrometer.core.instrument.Tags.of("step", step.name()), value);
        }
    }

    /** Refreshes the standing gauge and repeats an ERROR alert (every {@code stuck-alert-interval}) while any step is STUCK. */
    private void reportStuck() {
        java.util.Map<Step, Long> counts = sagas.countStuck();
        long total = 0;
        for (Step step : Step.values()) {
            long n = counts.getOrDefault(step, 0L);
            stuckNow.get(step).set(n);
            total += n;
        }
        java.time.Instant now = java.time.Instant.now();
        if (total > 0 && !now.isBefore(lastStuckAlert.plus(stuckAlertEvery))) {
            lastStuckAlert = now;
            alerts.raise("saga_stuck_standing", null, total + " stuck " + counts + " e.g. " + sagas.stuckSample(5));
        }
    }

    @Scheduled(fixedDelayString = "${booking.saga.sweep.interval-ms:5000}", initialDelayString = "${booking.saga.sweep.interval-ms:5000}")
    void scheduled() {
        if (enabled) {
            tick();
        }
    }

    /** One pass; public so a test (or an operator console) can drive it. @return the steps run */
    public int tick() {
        try {
            for (SagaStore.Overdue overdue : sagas.markOverdueStuck(STUCK_GRACE)) {
                meters.counter("saga_stuck", "step", overdue.step().name()).increment();
                alerts.raise("saga_overdue", overdue.bookingId(), overdue.step().name());
            }
            reportStuck();
            int total = 0;
            long end = System.nanoTime() + Duration.ofSeconds(4).toNanos();
            int ran;
            do {
                ran = runner.sweepOnce(BATCH);
                total += ran;
            } while (ran == BATCH && System.nanoTime() < end);
            return total;
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("saga sweep failed");
            return 0;
        }
    }
}
