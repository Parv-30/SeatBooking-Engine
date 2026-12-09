package dev.seatflow.booking.saga;

import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.store.SagaStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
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
    static final int BATCH = 5;
    private static final Logger LOG = LoggerFactory.getLogger(SagaSweep.class);

    private final SagaStore sagas;
    private final SagaRunner runner;
    private final SagaAlerts alerts;
    private final MeterRegistry meters;
    private final boolean enabled;

    public SagaSweep(SagaStore sagas, SagaRunner runner, SagaAlerts alerts, MeterRegistry meters,
            @Value("${booking.saga.sweep.enabled:true}") boolean enabled) {
        this.sagas = sagas;
        this.runner = runner;
        this.alerts = alerts;
        this.meters = meters;
        this.enabled = enabled;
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
            List<Step> overdue = sagas.markOverdueStuck(STUCK_GRACE);
            for (Step step : overdue) {
                meters.counter("saga_stuck", "step", step.name()).increment();
                alerts.raise("saga_overdue", null, step.name());
            }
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
