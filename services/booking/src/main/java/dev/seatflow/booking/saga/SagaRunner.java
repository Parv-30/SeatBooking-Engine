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

    public SagaRunner(SagaStore sagas, BookingStore bookings, List<SagaStepHandler> handlers, PlatformTransactionManager transactions,
            MeterRegistry meters, SagaAlerts alerts, @Value("${booking.saga.lease:30s}") Duration lease) {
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
        this.owner = host() + "-" + UUID.randomUUID();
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

    /** One sweep pass: claims up to {@code limit} due steps and runs them. @return how many ran */
    public int sweepOnce(int limit) {
        int ran = 0;
        String token = newClaimToken();
        for (Claimed claimed : sagas.claimDue(token, lease, limit, handlers.keySet())) {
            try {
                execute(claimed, token);
            } catch (RuntimeException e) {
                LOG.atWarn().addKeyValue("bookingId", claimed.bookingId())
                        .addKeyValue("exceptionType", e.getClass().getSimpleName()).log("saga step failed to apply");
            }
            ran++;
        }
        return ran;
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
