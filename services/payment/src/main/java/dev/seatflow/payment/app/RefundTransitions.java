package dev.seatflow.payment.app;

import dev.seatflow.events.Actor;
import dev.seatflow.payment.app.PaymentTransitions.Via;
import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.RefundContext;
import dev.seatflow.payment.domain.RefundMachine;
import dev.seatflow.payment.domain.RefundStatus;
import dev.seatflow.payment.domain.RefundTrigger;
import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
import dev.seatflow.payment.provider.RefundAnswer;
import dev.seatflow.payment.provider.RefundAnswer.Attention;
import dev.seatflow.payment.provider.RefundAnswer.Failed;
import dev.seatflow.payment.provider.RefundAnswer.NotFound;
import dev.seatflow.payment.provider.RefundAnswer.Processing;
import dev.seatflow.payment.provider.RefundAnswer.Rejected;
import dev.seatflow.payment.provider.RefundAnswer.Succeeded;
import dev.seatflow.payment.provider.RefundAnswer.Uncertain;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.RefundStore;
import dev.seatflow.payment.store.RefundWork;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.OutboxWriter;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.work.Backoff;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The refund state changes of RFC 0002 5.3, R2 to R7. Every method takes the booking advisory lock, then the payment
 * row lock, then the refund row lock (the order of {@link RefundCreator}), asks {@link RefundMachine} what the
 * trigger means in the current state and lets {@code RefundStore} apply exactly that decision. The provider is never
 * called here, so no transaction waits on the network.
 *
 * <p>A refund settles (R5) only on a matched posted record from a status query or a webhook; a create answer, even
 * {@code succeeded}, only means the provider accepted it. A wrong or foreign record is alerted and applied to nothing.
 */
@Service
public class RefundTransitions {

    /** What {@link #apply} did. {@code decision} is the machine's, whether or not it changed the row. */
    public record Applied(RefundStatus before, RefundStatus after, Decision decision) {

        public boolean moved() {
            return before != after;
        }
    }

    /** What to send to the provider after a transaction committed R2 or R7. */
    public record Send(UUID refundId, String reference, UUID providerPaymentId, long amountPaise,
                       Map<String, String> metadata, UUID providerRefundId) {
    }

    /** Answered attempts after which a refund is escalated (R6). */
    static final int MAX_ANSWERED = 20;
    /**
     * Queries after which a PENDING refund the provider keeps not showing by reference is escalated (R6,
     * {@code PENDING_NOT_VISIBLE}): its create was answered, so these never count toward {@link #MAX_ANSWERED}, and
     * without a bound the refund would loop PENDING, UNKNOWN, PENDING for ever. Five queries span the back-off
     * (about a minute) and are far more than a provider's own read-after-write delay.
     */
    static final int MAX_NOT_VISIBLE = 5;
    private static final Logger LOG = LoggerFactory.getLogger(RefundTransitions.class);
    /** The 5 s grace has passed whenever the row was claimed: its retry time is the grace. */
    private static final RefundContext DUE = new RefundContext(true);

    private final Locks locks;
    private final PaymentStore payments;
    private final RefundStore refunds;
    private final OutboxWriter outbox;
    private final MeterRegistry meters;

    public RefundTransitions(Locks locks, PaymentStore payments, RefundStore refunds, OutboxWriter outbox,
                             MeterRegistry meters) {
        this.locks = locks;
        this.payments = payments;
        this.refunds = refunds;
        this.outbox = outbox;
        this.meters = meters;
    }

    /** Back-off of the next attempt (SLOW: refunds back off up to five minutes). */
    public static Duration retryDelay(int attempt) {
        return Backoff.SLOW.delay(Math.min(Math.max(attempt, 0), 30), ThreadLocalRandom.current().nextDouble());
    }

    // ---- the worker's gates -------------------------------------------------------------------------------

    /** REQUESTED: R2, then the request to send. Empty when the row is no longer REQUESTED. */
    @Transactional
    public Optional<Send> startSend(UUID refundId) {
        RefundWork w = lock(refundId).orElse(null);
        if (w == null || w.status() != RefundStatus.REQUESTED || w.providerPaymentId() == null) {
            return Optional.empty();
        }
        Decision decision = RefundMachine.decide(w.status(), RefundTrigger.WORKER_TICK, DUE);
        require(decision.action() == Decision.Action.MOVE && "R2".equals(decision.id()), "REQUESTED tick is R2");
        require(refunds.toPending(decision, w), "refund changed under its lock");
        return Optional.of(send(w));
    }

    /** UNKNOWN, after the provider said it has no such refund: R2, the same request again with the same key. */
    @Transactional
    public Optional<Send> resendGate(UUID refundId) {
        RefundWork w = lock(refundId).orElse(null);
        if (w == null || w.status() != RefundStatus.UNKNOWN || w.providerPaymentId() == null) {
            return Optional.empty();
        }
        Decision decision = RefundMachine.resend(w.status());
        require(decision.action() == Decision.Action.MOVE, "UNKNOWN resends");
        require(refunds.toPending(decision, w), "refund changed under its lock");
        return Optional.of(send(w));
    }

    // ---- applying an answer -------------------------------------------------------------------------------

    @Transactional
    public Applied apply(UUID refundId, RefundAnswer answer, Via via) {
        RefundWork w = lock(refundId).orElseThrow(() -> new IllegalArgumentException("no such refund"));
        return applyLocked(w, answer, via);
    }

    /**
     * The caller holds the booking lock, the payment row lock and the refund row lock and passes the row it read
     * under them (the webhook path, or {@link #apply}).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Applied applyLocked(RefundWork w, RefundAnswer answer, Via via) {
        try (var c = MDC.putCloseable(CorrelationFilter.CORRELATION_ID, w.correlationId());
             var t = MDC.putCloseable(CorrelationFilter.TRACE_ID, w.traceId())) {
            return applyOnce(w, answer, via);
        }
    }

    /** What the machine would do with this answer, without doing it (the attempts counter aside). */
    public Decision decisionFor(RefundWork w, RefundAnswer answer, Via via) {
        RefundTrigger trigger = trigger(w, answer, via);
        return trigger == null ? new Decision(Decision.Action.STALE, "", Decision.Effect.NONE)
                : RefundMachine.decide(w.status(), trigger, DUE);
    }

    private static RefundTrigger trigger(RefundWork w, RefundAnswer answer, Via via) {
        return switch (answer) {
            case Succeeded s -> {
                if (via == Via.CREATE) {
                    // only a status query or a webhook can settle: a create answer just says it was accepted
                    yield RefundMatcher.ours(w, s.r()) ? RefundTrigger.ANSWER_ACCEPTED : RefundTrigger.MISMATCH;
                }
                yield RefundMatcher.match(w, s.r()) == RefundMatcher.Match.MATCHED ? RefundTrigger.POSTED_MATCHED
                        : RefundTrigger.MISMATCH;
            }
            case Processing p -> RefundMatcher.ours(w, p.r()) ? RefundTrigger.ANSWER_ACCEPTED : RefundTrigger.MISMATCH;
            case Attention a -> RefundMatcher.ours(w, a.r()) ? RefundTrigger.FAILED_OR_PERMANENT : RefundTrigger.MISMATCH;
            case Failed f -> RefundMatcher.ours(w, f.r()) ? RefundTrigger.FAILED_OR_PERMANENT : RefundTrigger.MISMATCH;
            case Rejected r -> RefundTrigger.FAILED_OR_PERMANENT;
            case Uncertain u -> RefundTrigger.ANSWER_TRANSIENT;
            // an UNKNOWN refund the provider does not know is resent by the worker (resendGate); a PENDING one
            // that vanished is as good as unknown; nothing else is changed by "not found"
            case NotFound n -> w.status() == RefundStatus.PENDING ? RefundTrigger.ANSWER_TRANSIENT : null;
        };
    }

    private Applied applyOnce(RefundWork w, RefundAnswer answer, Via via) {
        RefundTrigger trigger = trigger(w, answer, via);
        String escalationReason = null;
        if (answer instanceof Uncertain u && u.answered() && (w.status() == RefundStatus.PENDING
                || w.status() == RefundStatus.UNKNOWN) && refunds.countAnswered(w.refundId()) >= MAX_ANSWERED) {
            trigger = RefundTrigger.FAILED_OR_PERMANENT;
            escalationReason = "ATTEMPTS_EXHAUSTED";
        }
        if (answer instanceof NotFound && w.status() == RefundStatus.PENDING
                && refunds.countNotVisible(w.refundId()) >= MAX_NOT_VISIBLE) {
            trigger = RefundTrigger.FAILED_OR_PERMANENT;
            escalationReason = "PENDING_NOT_VISIBLE";
        }
        if (trigger == null) {
            return unchanged(w, new Decision(Decision.Action.STALE, "", Decision.Effect.NONE));
        }
        remember(w, answer, via);
        Decision decision = RefundMachine.decide(w.status(), trigger, DUE);
        return switch (decision.action()) {
            case MOVE -> move(decision, w, answer, via, escalationReason);
            case QUARANTINE -> {
                meters.counter("payment_refund_mismatch_total").increment();
                LOG.atError().addKeyValue("refundId", w.refundId()).addKeyValue("paymentId", w.paymentId())
                        .addKeyValue("alert", "REFUND_MISMATCH")
                        .log("the provider's refund is not the one expected (payment, reference, amount or ledger "
                                + "transaction differ): nothing applied");
                yield unchanged(w, decision);
            }
            case IMPOSSIBLE -> {
                LOG.atError().addKeyValue("refundId", w.refundId()).addKeyValue("state", w.status())
                        .addKeyValue("trigger", trigger).addKeyValue("alert", true)
                        .log("impossible provider answer for the refund state");
                yield unchanged(w, decision);
            }
            default -> {
                if (answer instanceof Uncertain u && u.alert()) {
                    LOG.atWarn().addKeyValue("refundId", w.refundId()).addKeyValue("code", u.code())
                            .addKeyValue("alert", true).log("uncertain provider answer for a refund");
                }
                yield unchanged(w, decision);
            }
        };
    }

    /** The provider's own refund id, the first time it is seen on an answer that is about this refund. */
    private void remember(RefundWork w, RefundAnswer answer, Via via) {
        ProviderRefund r = switch (answer) {
            case Succeeded s -> s.r();
            case Processing p -> p.r();
            case Attention a -> a.r();
            case Failed f -> f.r();
            default -> null;
        };
        if (r != null && RefundMatcher.ours(w, r)) {
            refunds.recordProviderRefund(w.refundId(), r.refundId());
            if (via != Via.CREATE) {
                refunds.clearNotVisible(w.refundId());       // seen by a query or a webhook, not just accepted on create
            }
        }
    }

    private Applied move(Decision decision, RefundWork w, RefundAnswer answer, Via via, String escalationReason) {
        return switch (decision.id()) {
            case "R3" -> {
                require(refunds.toPending(decision, w), "refund changed under its lock");
                yield new Applied(w.status(), RefundStatus.PENDING, decision);
            }
            case "R4" -> {
                require(refunds.toUnknown(decision, w, retryDelay(w.retryCount())), "refund changed under its lock");
                outbox.add(PaymentEvents.refundUnknown(w.refundId(), w.paymentId(), w.bookingId(), w.amountPaise()),
                        PaymentEvents.TOPIC, w.paymentId().toString());
                LOG.atWarn().addKeyValue("refundId", w.refundId()).addKeyValue("alert", answer instanceof Uncertain u && u.alert())
                        .log("refund outcome unknown, will query the provider");
                yield new Applied(w.status(), RefundStatus.UNKNOWN, decision);
            }
            case "R5" -> settle(decision, w, ((Succeeded) answer).r(), via);
            case "R6" -> escalate(decision, w, escalationReason != null ? escalationReason : reason(answer));
            default -> throw new IllegalStateException("transition " + decision.id() + " does not follow an answer");
        };
    }

    /** R5: reserved to refunded on the payment and SETTLED on the refund, or neither; then the two events. */
    private Applied settle(Decision decision, RefundWork w, ProviderRefund r, Via via) {
        payments.moveReservedToRefunded(w.paymentId(), w.reservedPaise(), w.amountPaise());
        require(refunds.toSettled(decision, w, r.ledgerTransactionId()), "refund changed under its lock");
        String source = via == Via.WEBHOOK ? "WEBHOOK" : "STATUS_QUERY";
        outbox.add(PaymentEvents.refundLedgerPosted(w.reference(), w.paymentId(), w.bookingId(), w.amountPaise(),
                r.ledgerTransactionId(), source), PaymentEvents.TOPIC, w.paymentId().toString());
        outbox.add(PaymentEvents.refundSettled(w.refundId(), w.paymentId(), w.bookingId(), w.amountPaise(),
                r.ledgerTransactionId()), PaymentEvents.TOPIC, w.paymentId().toString());
        return new Applied(w.status(), RefundStatus.SETTLED, decision);
    }

    private Applied escalate(Decision decision, RefundWork w, String reason) {
        require(refunds.toEscalated(decision, w, reason), "refund changed under its lock");
        outbox.add(PaymentEvents.refundEscalated(w.refundId(), w.paymentId(), w.bookingId(), reason),
                PaymentEvents.TOPIC, w.paymentId().toString());
        meters.counter("payment_refund_escalated_total").increment();
        LOG.atError().addKeyValue("refundId", w.refundId()).addKeyValue("paymentId", w.paymentId())
                .addKeyValue("reason", reason).addKeyValue("alert", "REFUND_ESCALATED")
                .log("refund escalated for manual action; the cap stays reserved");
        return new Applied(w.status(), RefundStatus.FAILED_ESCALATED, decision);
    }

    /** A short token for the escalation reason; provider text is never copied in beyond a closed character set. */
    private static String reason(RefundAnswer answer) {
        return switch (answer) {
            case Failed f -> "PROVIDER_FAILED";
            case Attention a -> "PROVIDER_ATTENTION";
            case Rejected r -> "PROVIDER_REJECTED_" + token(r.code());
            default -> "PROVIDER_ANSWER";
        };
    }

    private static String token(String code) {
        String clean = code == null ? "" : code.replaceAll("[^A-Za-z0-9_.:-]", "_");
        if (clean.isEmpty()) {
            return "UNKNOWN";
        }
        return clean.length() > 64 ? clean.substring(0, 64) : clean;
    }

    // ---- R7: admin retry ----------------------------------------------------------------------------------

    /**
     * FAILED_ESCALATED to PENDING (RFC 0002 5.3 R7), inside the caller's transaction: pays {@code amount_paise}
     * (Payment's own recomputed value), never the requested one. Reserves the missing part first, under the cap and
     * the payment lock, so nothing is counted twice. State, reservation and event commit together or not at all;
     * the provider call is made by the caller after commit; its key is stored with the row so that, if the process
     * dies first, the worker sends the retry instead of re-escalating from the old failed provider refund.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Send adminRetry(UUID refundId, Actor admin, String reasonCode, String providerKey) {
        RefundWork r = lock(refundId).orElseThrow(() -> new ApiException(404, "REFUND_NOT_FOUND"));
        Decision decision = RefundMachine.decide(r.status(), RefundTrigger.ADMIN_RETRY, DUE);
        if (decision.action() != Decision.Action.MOVE) {
            throw new ApiException(409, "NOT_ESCALATED");
        }
        if (r.amountPaise() == 0) {
            throw new ApiException(409, "NOTHING_TO_REFUND");
        }
        if (r.providerRefundId() == null && r.providerPaymentId() == null) {
            throw new ApiException(409, "PROVIDER_PAYMENT_UNKNOWN");   // nothing to retry and nothing to create on
        }
        long need = r.amountPaise() - r.reservedPaise();
        if (need > 0 && payments.tryReserve(r.paymentId(), need) == 0) {
            throw new ApiException(409, "REFUND_EXCEEDS_PAYMENT");
        }
        require(refunds.toRetried(decision, r), "refund changed under its lock");
        refunds.rememberRetryKey(r.refundId(), providerKey);       // a crash before the dispatch is finished by the worker
        outbox.add(PaymentEvents.refundRetried(r.refundId(), r.paymentId(), r.bookingId(), r.amountPaise(), admin,
                reasonCode), PaymentEvents.TOPIC, r.paymentId().toString());
        return send(r);
    }

    /** The provider refund a failed or escalated answer is about, when it is this refund's (the retry goes to it). */
    static Optional<UUID> failedProviderRefund(RefundWork w, RefundAnswer answer) {
        ProviderRefund r = switch (answer) {
            case Failed f -> f.r();
            case Attention a -> a.r();
            default -> null;
        };
        return r != null && r.refundId() != null && RefundMatcher.ours(w, r) ? Optional.of(r.refundId())
                : Optional.empty();
    }

    /** The request of a refund that is PENDING after R2 or R7, read without locks (an admin resend repeats it). */
    public Optional<Send> pendingSend(UUID refundId) {
        return refunds.work(refundId).filter(w -> w.status() == RefundStatus.PENDING
                && (w.providerRefundId() != null || w.providerPaymentId() != null)).map(this::send);
    }

    /** The provider's id of the payment, learned from a status query, so refunds of it can be sent. */
    @Transactional
    public void learnProviderPayment(UUID paymentId, UUID providerPaymentId) {
        payments.recordProviderPaymentId(paymentId, providerPaymentId);
    }

    // ---- facts --------------------------------------------------------------------------------------------

    private Optional<RefundWork> lock(UUID refundId) {
        UUID[] owners = refunds.ownersOf(refundId).orElse(null);
        if (owners == null) {
            return Optional.empty();
        }
        locks.booking(owners[0]);                                  // always first, then the payment, then the refund
        payments.lockWork(owners[1]).orElseThrow();
        return refunds.lockWork(refundId);
    }

    private Send send(RefundWork w) {
        String cause = refunds.causationEventId(w.refundId()).orElse(w.correlationId());
        return new Send(w.refundId(), w.reference(), w.providerPaymentId(), w.amountPaise(),
                Map.of("bookingId", w.bookingId().toString(), "correlationId", w.correlationId(),
                        "causationId", cause, "traceId", w.traceId()), w.providerRefundId());
    }

    private static Applied unchanged(RefundWork w, Decision decision) {
        return new Applied(w.status(), w.status(), decision);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalStateException(message);
        }
    }
}
