package dev.seatflow.booking.saga;

import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.store.SagaWake;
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
 * claims due steps with {@code SKIP LOCKED} leases and runs them on a bounded pool (a batch after another while batches are
 * full; a confirm made due wakes it at once, so the 5 s tick is only the safety net). A step stopped for a person (a stale or buggy
 * release) has no retry time and is not claimed.
 */
@Component
public class SagaSweep {

    static final Duration STUCK_GRACE = Duration.ofMinutes(5);
    /** Most steps one claim may take: they wait in a queue of {@code threads} workers under one lease, see {@link #batchFor}. */
    static final int WAITING_ROUNDS = 3;
    private static final Logger LOG = LoggerFactory.getLogger(SagaSweep.class);

    private final SagaStore sagas;
    private final SagaRunner runner;
    private final SagaAlerts alerts;
    private final MeterRegistry meters;
    private volatile boolean enabled;
    private final int batch;
    private final Duration budget;
    private final java.util.concurrent.atomic.AtomicBoolean wakeQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.ExecutorService waker = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "saga-wake");
        t.setDaemon(true);
        return t;
    });
    private final Duration stuckAlertEvery;
    private final java.util.Map<Step, java.util.concurrent.atomic.AtomicLong> stuckNow = new java.util.EnumMap<>(Step.class);
    private java.time.Instant lastStuckAlert = java.time.Instant.MIN;

    public SagaSweep(SagaStore sagas, SagaRunner runner, SagaAlerts alerts, MeterRegistry meters,
            @Value("${booking.saga.sweep.enabled:true}") boolean enabled,
            @Value("${booking.saga.stuck-alert-interval:5m}") Duration stuckAlertEvery,
            @Value("${booking.saga.sweep.threads:8}") int threads, @Value("${booking.saga.sweep.batch:16}") int batch,
            @Value("${booking.saga.sweep.budget:4s}") Duration budget, SagaWake wake,
            @Value("${booking.saga.sweep.wake-on-confirm:true}") boolean wakeOnConfirm) {
        this.sagas = sagas;
        this.runner = runner;
        this.alerts = alerts;
        this.meters = meters;
        this.enabled = enabled;
        this.stuckAlertEvery = stuckAlertEvery;
        this.batch = batchFor(threads, batch);
        this.budget = budget;
        if (wakeOnConfirm) {
            wake.listen(this::wake);
        }
        for (Step step : Step.values()) {
            java.util.concurrent.atomic.AtomicLong value = new java.util.concurrent.atomic.AtomicLong();
            stuckNow.put(step, value);
            meters.gauge("saga_stuck_current", io.micrometer.core.instrument.Tags.of("step", step.name()), value);
        }
    }

    /**
     * Steps claimed per pass: at most {@code WAITING_ROUNDS} x {@code threads}, so a step waiting for a thread starts within
     * about three step times, well inside half of the 30 s lease (the runner hands back what waited longer), and at least 1.
     */
    static int batchFor(int threads, int configured) {
        return Math.max(1, Math.min(configured, WAITING_ROUNDS * Math.max(1, threads)));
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
            return drain();
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("saga sweep failed");
            return 0;
        }
    }

    /**
     * Claims and runs due steps, a batch after another while batches come back full and the budget lasts. If the budget
     * ended on a full batch there is more waiting: the next pass is asked for at once instead of in 5 s.
     */
    private int drain() {
        int total = 0;
        long end = System.nanoTime() + budget.toNanos();
        int ran;
        do {
            ran = runner.sweepOnce(batch);
            total += ran;
        } while (ran == batch && System.nanoTime() < end);
        if (ran == batch) {
            wake();
        }
        return total;
    }

    /**
     * Asks for a drain now on the wake thread (coalesced: while one is waiting to start, further calls add nothing).
     * Called after the commit that made a confirm due and when a drain left a backlog. Does nothing while the sweep is off.
     */
    void wake() {
        if (!enabled || !wakeQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            waker.execute(() -> {
                wakeQueued.set(false);
                try {
                    drain();
                } catch (RuntimeException e) {
                    LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("saga wake pass failed");
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            wakeQueued.set(false);
        }
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        waker.shutdown();
    }
}
