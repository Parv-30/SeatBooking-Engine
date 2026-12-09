package dev.seatflow.payment.app;

import dev.seatflow.payment.app.PaymentTransitions.Via;
import dev.seatflow.payment.app.RefundTransitions.Applied;
import dev.seatflow.payment.app.RefundTransitions.Send;
import dev.seatflow.payment.domain.RefundStatus;
import dev.seatflow.payment.provider.ProviderAnswer;
import dev.seatflow.payment.provider.ProviderAnswer.Processing;
import dev.seatflow.payment.provider.ProviderAnswer.Succeeded;
import dev.seatflow.payment.provider.ProviderClient;
import dev.seatflow.payment.provider.RefundAnswer;
import dev.seatflow.payment.provider.RefundAnswer.NotFound;
import dev.seatflow.payment.store.RefundStore;
import dev.seatflow.payment.store.RefundWork;
import dev.seatflow.platform.web.CorrelationFilter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The refund worker of RFC 0002 5.3 and 6.7: a one second tick that claims due refunds with a lease (SKIP LOCKED),
 * talks to the provider outside any transaction and hands every answer to {@link RefundTransitions}. It never
 * changes a status itself, and it never touches a seat: a refund that is stuck blocks nothing.
 *
 * <ul>
 *   <li>REQUESTED: R2, then {@code createRefund} with the reference as the idempotency key.</li>
 *   <li>PENDING (due after its 5 s grace, or its worker died after R2 and its lease ran out): query by reference.
 *       Posted: R5. Not found: it is as good as unknown (R4), and resent from there with the same key.</li>
 *   <li>UNKNOWN: query. Found: apply. Not found: R2 and resend with the same key.</li>
 *   <li>FAILED_ESCALATED: query every 15 minutes; a posted refund settles (R5).</li>
 * </ul>
 * A provider outage only leaves refunds UNKNOWN (unanswered requests do not count toward R6's 20 attempts). A
 * refund unsettled over an hour is alerted once.
 */
@Component
public class RefundWorker implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(RefundWorker.class);
    static final Duration LEASE = Duration.ofSeconds(30);
    private static final int BATCH = 10;
    private static final Duration GRACE = Duration.ofSeconds(5);

    private final RefundStore refunds;
    private final RefundTransitions transitions;
    private final ProviderClient provider;
    private final MeterRegistry meters;
    private final boolean schedule;
    private final boolean configured;
    private final int sweepEvery;
    private final String owner = hostName() + "-refunds-" + UUID.randomUUID();

    private volatile boolean stopping;
    private ScheduledExecutorService executor;
    private int ticks;

    public RefundWorker(RefundStore refunds, RefundTransitions transitions, ProviderClient provider,
                        MeterRegistry meters, @Value("${payment.worker.schedule:true}") boolean schedule,
                        @Value("${payment.worker.sweep-every-ticks:5}") int sweepEvery,
                        @Value("${provider.base-url:}") String baseUrl, @Value("${provider.api-key:}") String apiKey) {
        this.refunds = refunds;
        this.transitions = transitions;
        this.provider = provider;
        this.meters = meters;
        this.schedule = schedule;
        this.sweepEvery = Math.max(1, sweepEvery);
        // the payment worker already fails fast or alerts loudly when the provider is not configured
        this.configured = !baseUrl.isBlank() && !apiKey.isBlank();
    }

    private static String hostName() {
        String host = System.getenv("HOSTNAME");
        return host == null || host.isBlank() ? "payment" : host;
    }

    /** One pass: due refunds, then the over-an-hour alert every few passes. Returns the refunds handled. */
    public int tick() {
        List<UUID> claimed = refunds.claimDue(owner, LEASE, BATCH);
        int handled = 0;
        for (UUID id : claimed) {
            if (stopping) {
                refunds.releaseLease(id, owner);               // not started: hand it back at once
                continue;
            }
            handle(id);
            handled++;
        }
        if (ticks++ % sweepEvery == 0 && !stopping) {
            alertSlow();
        }
        return handled;
    }

    /** One claimed refund. The lease is confirmed first: a row whose lease ran out may belong to another replica. */
    public void handle(UUID id) {
        if (!refunds.leaseHeld(id, owner)) {
            LOG.atWarn().addKeyValue("refundId", id).log("lease lost before the step, leaving the refund");
            return;
        }
        RefundWork w = refunds.work(id).orElse(null);
        if (w == null) {
            return;
        }
        try (var c = MDC.putCloseable(CorrelationFilter.CORRELATION_ID, w.correlationId());
             var t = MDC.putCloseable(CorrelationFilter.TRACE_ID, w.traceId())) {
            switch (w.status()) {
                case REQUESTED -> requested(w);
                case PENDING, UNKNOWN, FAILED_ESCALATED -> query(w);
                case SETTLED -> refunds.releaseLease(id, owner);
            }
        } catch (RuntimeException e) {
            LOG.atError().addKeyValue("refundId", id).setCause(e).log("refund step failed, will retry");
            refunds.defer(id, owner, RefundTransitions.retryDelay(w.retryCount()));
        }
    }

    private void requested(RefundWork w) {
        if (w.providerPaymentId() == null && !learnProviderPayment(w)) {
            refunds.defer(w.refundId(), owner, RefundTransitions.retryDelay(w.retryCount()));
            return;
        }
        Optional<Send> send = transitions.startSend(w.refundId());      // R2
        if (send.isEmpty()) {
            refunds.defer(w.refundId(), owner, RefundTransitions.retryDelay(w.retryCount()));
            return;
        }
        sendAndApply(w, send.get());
    }

    private void query(RefundWork w) {
        if (!refunds.extendLease(w.refundId(), owner, LEASE)) {
            return;                                            // lease lost: the new holder works on it
        }
        RefundAnswer answer = provider.refundByReference(w.reference());
        if (w.retryProviderKey() != null && (w.status() == RefundStatus.PENDING || w.status() == RefundStatus.UNKNOWN)) {
            // An admin retry (R7) was committed but its provider call is not known to have been answered: the provider
            // still shows the old failed refund. Send the admin's retry, with its key, rather than re-escalate.
            Optional<UUID> failed = RefundTransitions.failedProviderRefund(w, answer);
            if (failed.isPresent()) {
                RefundAnswer retried = provider.retryRefund(failed.get(), w.retryProviderKey());
                Applied applied = transitions.apply(w.refundId(), retried, Via.CREATE);
                if (!(retried instanceof RefundAnswer.Uncertain)) {
                    refunds.clearRetryKey(w.refundId(), w.retryProviderKey());
                }
                LOG.atInfo().addKeyValue("refundId", w.refundId()).log("finished an admin retry whose dispatch was lost");
                finish(w, applied);
                return;
            }
        }
        if (answer instanceof NotFound && w.status() == RefundStatus.UNKNOWN) {
            // The provider has no such refund: the earlier send never landed. Resend, same key (R2).
            if (w.providerPaymentId() == null && !learnProviderPayment(w)) {
                refunds.defer(w.refundId(), owner, RefundTransitions.retryDelay(w.retryCount()));
                return;
            }
            Optional<Send> resend = transitions.resendGate(w.refundId());
            if (resend.isPresent()) {
                LOG.atInfo().addKeyValue("refundId", w.refundId()).log("resending the refund with the same key");
                sendAndApply(w, resend.get());
                return;
            }
        }
        finish(w, transitions.apply(w.refundId(), answer, Via.STATUS_QUERY));
    }

    private void sendAndApply(RefundWork w, Send send) {
        if (!refunds.extendLease(w.refundId(), owner, LEASE)) {
            LOG.atWarn().addKeyValue("refundId", w.refundId()).log("lease lost before the provider call");
            return;
        }
        RefundAnswer answer = call(send, null);
        finish(w, transitions.apply(w.refundId(), answer, Via.CREATE));
    }

    /** The provider call of a send: the retry of the provider's refund when it has one and an admin asked, else a create. */
    RefundAnswer call(Send send, String adminProviderKey) {
        if (adminProviderKey != null && send.providerRefundId() != null) {
            return provider.retryRefund(send.providerRefundId(), adminProviderKey);
        }
        return provider.createRefund(send.reference(), send.providerPaymentId(), send.amountPaise(), send.metadata());
    }

    /**
     * R7's provider call, after the admin's transaction committed. No lease: the worker waits out the 5 s grace and
     * only queries, and every provider call here is idempotent (the admin's key, or the reference).
     *
     * @return what happened, or empty when the refund is no longer PENDING (the request is not repeated)
     */
    public Optional<Applied> dispatchAdminRetry(UUID refundId, String adminProviderKey) {
        Optional<Send> send = transitions.pendingSend(refundId);
        if (send.isEmpty()) {
            return Optional.empty();
        }
        RefundAnswer answer = call(send.get(), adminProviderKey);
        Applied applied = transitions.apply(refundId, answer, Via.CREATE);
        if (!(answer instanceof RefundAnswer.Uncertain)) {
            refunds.clearRetryKey(refundId, adminProviderKey);   // answered: the worker has nothing left to finish
        }
        return Optional.of(applied);
    }

    /** After an answer: the row either carries its own schedule (R4, R5, R6) or is scheduled here. */
    private void finish(RefundWork w, Applied applied) {
        Duration delay = switch (applied.after()) {
            case FAILED_ESCALATED -> RefundStore.ESCALATED_POLL;
            case PENDING -> max(GRACE, RefundTransitions.retryDelay(w.retryCount()));
            default -> RefundTransitions.retryDelay(w.retryCount());
        };
        refunds.defer(w.refundId(), owner, delay);             // a no-op once a move cleared the lease
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** The payment's provider id, when the payment row has none yet: asked of the provider by the booking reference. */
    private boolean learnProviderPayment(RefundWork w) {
        if (!refunds.extendLease(w.refundId(), owner, LEASE)) {
            return false;
        }
        ProviderAnswer answer = provider.byReference(w.bookingId().toString());
        var found = switch (answer) {
            case Succeeded s -> s.p();
            case Processing p -> p.p();
            default -> null;
        };
        if (found == null || found.paymentId() == null || !w.bookingId().toString().equals(found.reference())) {
            LOG.atWarn().addKeyValue("refundId", w.refundId()).addKeyValue("alert", true)
                    .log("the payment's provider id is unknown and could not be learned: refund waits");
            return false;
        }
        transitions.learnProviderPayment(w.paymentId(), found.paymentId());
        return true;
    }

    private void alertSlow() {
        try {
            for (UUID id : refunds.slowUnsettled(BATCH)) {
                if (refunds.markSlowAlerted(id)) {
                    meters.counter("payment_refund_unsettled_over_1h_total").increment();
                    LOG.atError().addKeyValue("refundId", id).addKeyValue("alert", "REFUND_UNSETTLED_OVER_1H")
                            .log("refund unsettled for over an hour");
                }
            }
        } catch (RuntimeException e) {
            LOG.atError().setCause(e).log("unsettled-refund alert pass failed, will retry");
        }
    }

    // ---- lifecycle ------------------------------------------------------------------------------------------

    @Override
    public void start() {
        if (!schedule || !configured) {
            return;
        }
        stopping = false;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "refund-worker");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(() -> {
            try {
                tick();
            } catch (RuntimeException e) {
                LOG.atError().setCause(e).log("refund worker pass failed");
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
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }
}
