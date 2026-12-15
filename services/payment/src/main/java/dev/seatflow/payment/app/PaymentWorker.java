package dev.seatflow.payment.app;

import dev.seatflow.payment.app.PaymentTransitions.Applied;
import dev.seatflow.payment.app.PaymentTransitions.Charge;
import dev.seatflow.payment.app.PaymentTransitions.Tick;
import dev.seatflow.payment.app.PaymentTransitions.Via;
import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.provider.ProviderAnswer;
import dev.seatflow.payment.provider.ProviderAnswer.NotFound;
import dev.seatflow.payment.provider.ProviderAnswer.Processing;
import dev.seatflow.payment.provider.ProviderClient;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.PaymentWork;
import dev.seatflow.platform.web.CorrelationFilter;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The payment worker of RFC 0002 section 6.5 and 6.7: a one second tick that claims due payments with a lease
 * (SKIP LOCKED, so replicas never take the same row), talks to the provider outside any transaction, and hands
 * every answer to {@link PaymentTransitions}. It never changes a status itself.
 *
 * <ul>
 *   <li>INITIATED: P2 (or P8), then {@code createPayment} with the booking's own idempotency key.</li>
 *   <li>CAPTURE_PENDING with an expired lease: P4 (the call may have gone out).</li>
 *   <li>UNKNOWN: query by reference. Found: apply. Not found and in time and not flagged: resend with the same
 *       key. Not found or still processing after pay_by or on a flagged booking: {@code resolve}.</li>
 *   <li>CAPTURED older than 5 s: query by reference and apply.</li>
 * </ul>
 *
 * <p>The claimed rows of a pass are handled by a small bounded pool ({@code payment.worker.threads}), because a
 * pass spends nearly all its time waiting for the provider. Each row is still handled by exactly one thread, from
 * its own lease, so the semantics of one row are those of the single-threaded worker; the pass returns when every
 * row of it is finished. While a pass finds a full batch the next one starts at once, instead of waiting a second.
 *
 * <p>It also runs {@link MismatchVerifier#sweep} on every tick and {@link OwedRefunds#sweep} every few ticks. A provider outage only leaves payments UNKNOWN: the
 * lease, the retry time and the status change are all committed before and after the call, never during it.
 */
@Component
public class PaymentWorker implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentWorker.class);
    static final Duration LEASE = Duration.ofSeconds(30);
    /** Rows that wait for a thread must still have their lease: waves of provider timeouts (8.5 s) fit in {@link #LEASE}. */
    private static final int MAX_WAVES = 3;
    /** Back-to-back passes before the scheduler gives control back (the sweeps run on every pass anyway). */
    private static final int MAX_BACK_TO_BACK = 20;
    /** Provider calls left for the refund worker, the verifier and the owed-refund sweep within the bulkhead. */
    private static final int BULKHEAD_RESERVE = 2;
    private static final int SWEEP_BATCH = 10;
    private static final int WARN_EVERY_SECONDS = 60;
    private static final Duration SLOW = Duration.ofSeconds(5);

    private final PaymentStore payments;
    private final PaymentTransitions transitions;
    private final ProviderClient provider;
    private final OwedRefunds owedRefunds;
    private final MismatchVerifier verifier;
    private final boolean schedule;
    private final boolean configured;
    private final boolean disabled;
    private final Counter disabledTicks;
    private final int sweepEvery;
    private final String owner = hostName() + "-" + UUID.randomUUID();
    private final int threads;
    private final int batch;
    private final ExecutorService pool;
    private final AtomicInteger inFlight = new AtomicInteger();

    private volatile boolean stopping;
    private ScheduledExecutorService executor;
    private int ticks;

    public PaymentWorker(PaymentStore payments, PaymentTransitions transitions, ProviderClient provider,
                         OwedRefunds owedRefunds, MismatchVerifier verifier,
                         @Value("${payment.worker.schedule:true}") boolean schedule,
                         @Value("${payment.worker.sweep-every-ticks:5}") int sweepEvery,
                         @Value("${payment.worker.required:true}") boolean required,
                         @Value("${payment.worker.threads:8}") int threads,
                         @Value("${payment.worker.batch:16}") int batch,
                         @Value("${resilience4j.bulkhead.instances.provider.max-concurrent-calls:10}") int bulkhead,
                         MeterRegistry meters,
                         @Value("${provider.base-url:}") String baseUrl, @Value("${provider.api-key:}") String apiKey) {
        this.payments = payments;
        this.transitions = transitions;
        this.provider = provider;
        this.owedRefunds = owedRefunds;
        this.verifier = verifier;
        this.schedule = schedule;
        this.sweepEvery = Math.max(1, sweepEvery);
        // never more concurrent charges than the provider bulkhead lets through: a refused call would only turn
        // into an UNKNOWN payment that has to be queried again
        int allowed = Math.max(1, bulkhead - BULKHEAD_RESERVE);
        int wanted = Math.max(1, threads);
        this.threads = Math.min(wanted, allowed);
        if (this.threads < wanted) {
            LOG.atWarn().addKeyValue("requested", wanted).addKeyValue("used", this.threads)
                    .log("payment.worker.threads is above the provider bulkhead less {}, using fewer", BULKHEAD_RESERVE);
        }
        this.batch = Math.max(1, Math.min(batch, this.threads * MAX_WAVES));
        this.pool = this.threads > 1 ? newPool(this.threads) : null;
        this.configured = !baseUrl.isBlank() && !apiKey.isBlank();
        this.disabled = schedule && !configured;
        if (disabled && required) {
            throw new IllegalStateException("payment worker is enabled but provider.base-url or PROVIDER_API_KEY is empty: "
                    + "provide PROVIDER_BASE_URL and PROVIDER_API_KEY, or switch payment.worker.required off");
        }
        // 1 while the worker is meant to run but cannot: alert on it (readiness stays Postgres-only by design)
        Gauge.builder("payment_worker_disabled", this, w -> w.disabled ? 1 : 0).register(meters);
        this.disabledTicks = Counter.builder("payment_worker_disabled_ticks_total").register(meters);
        Gauge.builder("payment_worker_in_flight", inFlight, AtomicInteger::get).register(meters);
    }

    private static ExecutorService newPool(int threads) {
        AtomicInteger n = new AtomicInteger();
        var executor = new java.util.concurrent.ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
                    Thread thread = new Thread(r, "payment-charge-" + n.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static String hostName() {
        String host = System.getenv("HOSTNAME");
        return host == null || host.isBlank() ? "payment" : host;
    }

    // ---- one pass -----------------------------------------------------------------------------------------

    /** One pass: due payments, then the owed-refund sweep every few passes. Returns the payments handled. */
    public int tick() {
        List<UUID> claimed = payments.claimDue(owner, LEASE, batch);
        int handled = handleAll(claimed);
        if (!stopping) {
            try {
                verifier.sweep(SWEEP_BATCH);                         // wrong-amount payments whose verifying query is due
            } catch (RuntimeException e) {
                LOG.atError().setCause(e).log("mismatch verification pass failed, will retry");
            }
        }
        if (ticks++ % sweepEvery == 0) {
            owedRefunds.sweep(SWEEP_BATCH);
        }
        return handled;
    }

    /**
     * Handles the claimed rows, in parallel when there is a pool, and returns when all are done. A row that was not
     * started because the worker is stopping gets its lease back at once. One failing row never stops the others.
     */
    private int handleAll(List<UUID> claimed) {
        if (pool == null || pool.isShutdown() || stopping || claimed.size() < 2) {
            int handled = 0;
            for (UUID id : claimed) {
                if (runOne(id)) {
                    handled++;
                }
            }
            return handled;
        }
        List<Future<Boolean>> futures = new ArrayList<>(claimed.size());
        for (UUID id : claimed) {
            futures.add(pool.submit(() -> runOne(id)));
        }
        int handled = 0;
        for (Future<Boolean> future : futures) {
            try {
                if (future.get()) {
                    handled++;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;                                         // the rows left keep their leases and expire
            } catch (ExecutionException e) {
                LOG.atError().setCause(e.getCause()).log("payment step crashed, its lease will expire");
            }
        }
        return handled;
    }

    private boolean runOne(UUID id) {
        if (stopping) {
            payments.releaseLease(id, owner);                  // not started: hand it back at once
            return false;
        }
        inFlight.incrementAndGet();
        try {
            handle(id);
            return true;
        } catch (RuntimeException e) {
            LOG.atError().addKeyValue("paymentId", id).setCause(e).log("payment step failed, its lease will expire");
            return true;
        } finally {
            inFlight.decrementAndGet();
        }
    }

    /** Passes until the claim finds less than a full batch (or a cap, so the sweeps and a stop are never starved). */
    void drain() {
        for (int pass = 0; pass < MAX_BACK_TO_BACK; pass++) {
            int handled = tick();
            if (stopping || handled < batch) {
                return;
            }
        }
    }

    /**
     * One claimed payment. The lease is confirmed first: a batch can take longer than one lease, and a row whose
     * lease ran out may already belong to another replica, so it is not acted on at all.
     */
    public void handle(UUID id) {
        if (!payments.leaseHeld(id, owner)) {
            LOG.atWarn().addKeyValue("paymentId", id).log("lease lost before the step, leaving the payment");
            return;
        }
        PaymentWork w = payments.work(id).orElse(null);
        if (w == null) {
            return;
        }
        try (var c = MDC.putCloseable(CorrelationFilter.CORRELATION_ID, w.correlationId());
             var t = MDC.putCloseable(CorrelationFilter.TRACE_ID, w.traceId())) {
            switch (w.status()) {
                case INITIATED -> initiated(w);
                case CAPTURE_PENDING -> {
                    Applied applied = transitions.expireLease(id);
                    if (!applied.moved()) {
                        payments.defer(id, owner, SLOW);
                    }
                }
                case UNKNOWN -> unknown(w);
                case CAPTURED -> captured(w);
                case SETTLED, FAILED -> payments.releaseLease(id, owner);
            }
        } catch (RuntimeException e) {
            LOG.atError().addKeyValue("paymentId", id).setCause(e).log("payment step failed, will retry");
            payments.defer(id, owner, PaymentTransitions.retryDelay(w.retryCount(), null));
        }
    }

    private void initiated(PaymentWork w) {
        Charge charge = transitions.startCharge(w.paymentId());
        switch (charge) {
            case Charge.Send send -> send(w, send, Via.CREATE);
            case Charge.Closed closed -> LOG.atInfo().addKeyValue("paymentId", w.paymentId())
                    .log("payment closed before any charge was sent");
            case Charge.Skip skip -> payments.defer(w.paymentId(), owner, SLOW);
        }
    }

    private void unknown(PaymentWork w) {
        Tick tick = transitions.tick(w.paymentId(), false).orElse(null);
        if (tick == null || tick.decision().action() != Decision.Action.FLAG
                || tick.decision().effect() != Decision.Effect.QUERY) {
            payments.defer(w.paymentId(), owner, SLOW);
            return;
        }
        if (!payments.extendLease(w.paymentId(), owner, LEASE)) {
            return;                                            // lease lost: the new holder works on it
        }
        ProviderAnswer answer = provider.byReference(w.bookingId().toString());
        boolean closing = tick.ctx().payByPassed() || tick.ctx().bookingFlagged();
        if (answer instanceof NotFound && !closing) {
            // Not found within pay_by on an open booking: the earlier call never landed. Resend, same key.
            var resend = transitions.resendGate(w.paymentId());
            if (resend.isPresent()) {
                LOG.atInfo().addKeyValue("paymentId", w.paymentId()).log("resending the charge with the same key");
                send(w, resend.get(), Via.CREATE);
                return;
            }
            closing = true;                                    // a flag or pay_by appeared meanwhile
        }
        if (closing && (answer instanceof NotFound || answer instanceof Processing)) {
            // After pay_by or on a closed booking an in-flight charge must not capture later: resolve decides it.
            ProviderAnswer resolved = provider.resolve(w.bookingId().toString());
            finish(w, transitions.apply(w.paymentId(), resolved, Via.RESOLVE), resolved);
            return;
        }
        finish(w, transitions.apply(w.paymentId(), answer, Via.STATUS_QUERY), answer);
    }

    private void captured(PaymentWork w) {
        Tick tick = transitions.tick(w.paymentId(), false).orElse(null);
        if (tick == null || tick.decision().effect() != Decision.Effect.QUERY) {
            payments.defer(w.paymentId(), owner, Duration.ofSeconds(1));   // inside the 5 s grace
            return;
        }
        if (!payments.extendLease(w.paymentId(), owner, LEASE)) {
            return;
        }
        ProviderAnswer answer = provider.byReference(w.bookingId().toString());
        finish(w, transitions.apply(w.paymentId(), answer, Via.STATUS_QUERY), answer);
    }

    private void send(PaymentWork w, Charge.Send send, Via via) {
        if (!payments.extendLease(w.paymentId(), owner, LEASE)) {
            LOG.atWarn().addKeyValue("paymentId", w.paymentId()).log("lease lost before the provider call");
            return;
        }
        ProviderAnswer answer = provider.createPayment(send.key(), send.body());
        finish(w, transitions.apply(w.paymentId(), answer, via), answer);
    }

    /** A payment that did not move is scheduled again; one that moved already carries its own schedule. */
    private void finish(PaymentWork w, Applied applied, ProviderAnswer answer) {
        if (!applied.moved()) {
            payments.defer(w.paymentId(), owner, PaymentTransitions.retryDelay(w.retryCount(), answer));
        }
    }

    // ---- lifecycle ------------------------------------------------------------------------------------------

    @Override
    public void start() {
        if (!schedule) {
            return;
        }
        stopping = false;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "payment-worker");
            thread.setDaemon(true);
            return thread;
        });
        if (!configured) {
            // no charge work without the provider; say so loudly and keep saying so
            executor.scheduleWithFixedDelay(() -> {
                disabledTicks.increment();
                LOG.atError().addKeyValue("alert", true)
                        .log("payment worker is NOT running: provider.base-url or PROVIDER_API_KEY is empty");
            }, 0, WARN_EVERY_SECONDS, TimeUnit.SECONDS);
            return;
        }
        executor.scheduleWithFixedDelay(() -> {
            try {
                drain();
            } catch (RuntimeException e) {
                LOG.atError().setCause(e).log("payment worker pass failed");
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    /** Finishes the step in progress, hands back the leases of rows it had claimed but not started. */
    @Override
    public void stop() {
        stopping = true;
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(20, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
            executor = null;
        }
        if (pool != null) {
            pool.shutdown();                                   // the pass above has already waited for its rows
            try {
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pool.shutdownNow();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }
}
