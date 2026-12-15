package dev.seatflow.booking.saga;

import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.store.SagaStore.Claimed;
import dev.seatflow.platform.work.Backoff;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetAddress;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs saga steps for the lease holder (RFC 0002 section 6.7). A step is claimed with a lease (so two workers never run
 * it together and a crashed worker's lease simply expires), run by its {@link SagaStepHandler}, and its outcome is
 * written through the owner-checked {@link SagaStore}: a worker that lost its lease changes nothing. Used by the sweep
 * (every few seconds, any replica) and inline by {@link #runNow} (the request that scheduled the step).
 */
@Component
public class SagaRunner {

    private static final Logger LOG = LoggerFactory.getLogger(SagaRunner.class);
    private static final ThreadLocal<String> OWNER = new ThreadLocal<>();

    private final SagaStore sagas;
    private final BookingStore bookings;
    private final Map<Step, SagaStepHandler> handlers = new EnumMap<>(Step.class);
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final SagaAlerts alerts;
    private final Duration lease;
    private final String owner;
    private final java.util.concurrent.atomic.AtomicLong claims = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.ThreadPoolExecutor pool;
    private volatile boolean stopping;

    public SagaRunner(SagaStore sagas, BookingStore bookings, List<SagaStepHandler> handlers, PlatformTransactionManager transactions,
            MeterRegistry meters, SagaAlerts alerts, @Value("${booking.saga.lease:30s}") Duration lease,
            @Value("${booking.saga.sweep.threads:8}") int threads) {
        this.sagas = sagas;
        this.bookings = bookings;
        for (SagaStepHandler handler : handlers) {
            if (this.handlers.put(handler.step(), handler) != null) {
                throw new IllegalStateException("two handlers for " + handler.step());
            }
        }
        this.tx = new TransactionTemplate(transactions);
        this.meters = meters;
        this.alerts = alerts;
        this.lease = lease;
        this.pool = newPool(threads);
        meters.gauge("saga_steps_in_flight", inFlight);
        this.owner = host() + "-" + UUID.randomUUID();
    }

    /** {@code threads} daemon workers for the sweep's claimed steps; one thread (or fewer) means they run on the caller. */
    private static java.util.concurrent.ThreadPoolExecutor newPool(int threads) {
        if (threads <= 1) {
            return null;
        }
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ThreadPoolExecutor created = new java.util.concurrent.ThreadPoolExecutor(threads, threads, 60,
                java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "saga-step-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        created.allowCoreThreadTimeOut(true);
        return created;
    }

    private static String host() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "booking";
        }
    }

    /** The lease holder running the current step on this thread; only valid inside {@link SagaStepHandler#run}. */
    public static String currentOwner() {
        String current = OWNER.get();
        if (current == null) {
            throw new IllegalStateException("not running a saga step");
        }
        return current;
    }

    /** The steps that have a handler: the only ones this runner claims. */
    public Set<Step> handledSteps() {
        return handlers.keySet();
    }

    public String owner() {
        return owner;
    }

    /**
     * A lease token unique per claim ({@code owner-n}), so the owner check of the store separates two threads of this
     * process, and a worker whose lease expired from the one that took over, as well as two processes.
     */
    public String newClaimToken() {
        return owner + "-" + claims.incrementAndGet();
    }

    /**
     * Runs this booking's due step, and the steps it schedules next while they are due, until nothing is due or
     * {@code budget} is used up (checked between steps; one step is bounded by its own timeouts). Never throws: a
     * failure is a retry for the sweep.
     */
    public void runNow(UUID bookingId, Duration budget) {
        long end = System.nanoTime() + budget.toNanos();
        try {
            do {
                String token = newClaimToken();
                Optional<Claimed> claimed = sagas.claim(bookingId, token, lease, handlers.keySet());
                if (claimed.isEmpty() || !execute(claimed.get(), token)) {
                    return;
                }
            } while (System.nanoTime() < end);
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("bookingId", bookingId).addKeyValue("exceptionType", e.getClass().getSimpleName())
                    .log("inline saga run failed; the sweep takes over");
        }
    }

    /**
     * One sweep pass: claims up to {@code limit} due steps and runs them on the step pool ({@code booking.saga.sweep.threads}
     * threads), returning when all are finished. The rows share one lease token, which is safe because every write is
     * keyed by booking and step. A row that waited more than half the lease for a thread, or that was claimed as the
     * service stopped, is handed back unrun (its lease cleared) so another worker takes it at once instead of two
     * workers running it after the lease lapsed. @return how many were claimed
     */
    public int sweepOnce(int limit) {
        if (stopping) {
            return 0;
        }
        String token = newClaimToken();
        long claimedAt = System.nanoTime();
        List<Claimed> claimed = sagas.claimDue(token, lease, limit, handlers.keySet());
        if (claimed.isEmpty()) {
            return 0;
        }
        if (claimed.size() == 1 || pool == null) {
            for (Claimed one : claimed) {
                runClaimed(one, token, claimedAt);
            }
            return claimed.size();
        }
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(claimed.size());
        for (Claimed one : claimed) {
            try {
                futures.add(pool.submit(() -> runClaimed(one, token, claimedAt)));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                giveBack(one, token); // the pool is closing
            }
        }
        boolean interrupted = false;
        for (java.util.concurrent.Future<?> future : futures) {
            while (true) {
                try {
                    future.get();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true; // keep waiting: the steps already started must finish and write their outcome
                } catch (java.util.concurrent.ExecutionException e) {
                    break; // runClaimed catches everything it can; the lease expiry is the net
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return claimed.size();
    }

    private void runClaimed(Claimed claimed, String token, long claimedAt) {
        if (stopping || System.nanoTime() - claimedAt > lease.toNanos() / 2) {
            giveBack(claimed, token);
            return;
        }
        inFlight.incrementAndGet();
        try {
            execute(claimed, token);
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("bookingId", claimed.bookingId())
                    .addKeyValue("exceptionType", e.getClass().getSimpleName()).log("saga step failed to apply");
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private void giveBack(Claimed claimed, String token) {
        try {
            sagas.release(claimed.bookingId(), claimed.step(), token);
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("bookingId", claimed.bookingId())
                    .addKeyValue("exceptionType", e.getClass().getSimpleName()).log("could not hand a saga step back; its lease expires");
        }
    }

    /** Stops claiming; steps already running finish and write their outcome, the rest go back. */
    @jakarta.annotation.PreDestroy
    void stop() {
        stopping = true;
        if (pool != null) {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(15, java.util.concurrent.TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /** @return true when the step finished, so the next one it scheduled may be due */
    private boolean execute(Claimed claimed, String owner) {
        BookingStore.Origin origin = bookings.origin(claimed.bookingId()).orElse(new BookingStore.Origin(null, null));
        return Correlation.with(origin.correlationId(), origin.traceId(), () -> runAndRecord(claimed, owner));
    }

    private boolean runAndRecord(Claimed claimed, String owner) {
        StepOutcome outcome;
        OWNER.set(owner);
        try {
            outcome = handlers.get(claimed.step()).run(claimed.bookingId());
        } catch (RuntimeException e) {
            // a failed attempt is a retry: the step is idempotent
            LOG.atWarn().addKeyValue("bookingId", claimed.bookingId()).addKeyValue("step", claimed.step())
                    .addKeyValue("exceptionType", e.getClass().getSimpleName()).log("saga step threw");
            outcome = new StepOutcome.Retry("STEP_ERROR");
        } finally {
            OWNER.remove();
        }
        String kind = outcome.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
        meters.counter("saga_step_total", "step", claimed.step().name(), "outcome", kind).increment();
        UUID id = claimed.bookingId();
        Step step = claimed.step();
        switch (outcome) {
            case StepOutcome.Done d -> tx.executeWithoutResult(s -> sagas.done(id, step, owner));
            case StepOutcome.Retry r -> {
                Duration delay = Backoff.CHECKOUT.delay(claimed.retryCount(), ThreadLocalRandom.current().nextDouble());
                tx.executeWithoutResult(s -> sagas.retry(id, step, owner, r.code(), delay));
            }
            case StepOutcome.Stuck st -> {
                Boolean applied = tx.execute(s -> sagas.stuck(id, step, owner, st.code()));
                if (Boolean.TRUE.equals(applied)) {
                    meters.counter("saga_stuck", "step", step.name()).increment();
                    alerts.raise("saga_stuck", id, step + ":" + st.code());
                }
            }
        }
        return outcome instanceof StepOutcome.Done;
    }
}
