package dev.seatflow.payment.app;

import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.PaymentContext;
import dev.seatflow.payment.domain.PaymentMachine;
import dev.seatflow.payment.domain.PaymentStatus;
import dev.seatflow.payment.domain.PaymentTrigger;
import dev.seatflow.payment.provider.ProviderAnswer;
import dev.seatflow.payment.provider.ProviderAnswer.NoMoney;
import dev.seatflow.payment.provider.ProviderAnswer.NotFound;
import dev.seatflow.payment.provider.ProviderAnswer.Processing;
import dev.seatflow.payment.provider.ProviderAnswer.Succeeded;
import dev.seatflow.payment.provider.ProviderAnswer.Uncertain;
import dev.seatflow.payment.provider.ProviderModels.CreateProviderPayment;
import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.payment.store.BookingFlagStore;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.PaymentWork;
import dev.seatflow.platform.outbox.OutboxWriter;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.work.Backoff;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The payment state changes of the charge path (RFC 0002 section 5.2): P2 to P8 as the provider answers. Every
 * method takes the booking advisory lock first and then the payment row lock, asks {@link PaymentMachine} what
 * the trigger means in the current state, and lets {@code PaymentStore} apply exactly that decision with a
 * {@code version} guard. The provider is never called here, so no transaction waits on the network.
 *
 * <p>Hooks left for the webhook and refund tasks: a matched record on a FAILED payment (P9), a confirmed wrong
 * amount (P10) and the {@code CREATE_REFUND_R1} effect are decided by the machine but not applied here; they are
 * logged and left unchanged, and must call {@code RefundCreator.create} under these same locks when added.
 */
@Service
public class PaymentTransitions {

    /** Where an answer came from. A create response never settles a payment; a status query may. */
    public enum Via { CREATE, STATUS_QUERY, RESOLVE }

    /** What {@link #apply} did. {@code decision} is the machine's, whether or not it changed the row. */
    public record Applied(PaymentStatus before, PaymentStatus after, Decision decision) {

        public boolean moved() {
            return before != after;
        }
    }

    /** The first step of a payment: the request to send, or why nothing is to be sent. */
    public sealed interface Charge {
        /** P2 was applied; send {@code body} with {@code key}. */
        record Send(String key, CreateProviderPayment body) implements Charge {
        }

        /** P8 was applied (booking closed or pay_by passed): no charge exists or will. */
        record Closed() implements Charge {
        }

        record Skip() implements Charge {
        }
    }

    /** The machine's answer to a worker tick, with the facts it was based on. */
    public record Tick(PaymentWork work, Decision decision, PaymentContext ctx) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(PaymentTransitions.class);
    private static final Duration GRACE = Duration.ofSeconds(5);
    private static final int ATTEMPTS = 3;

    private enum Match { MATCH, WRONG_AMOUNT, OTHER }

    private final Locks locks;
    private final PaymentStore payments;
    private final BookingFlagStore flags;
    private final OutboxWriter outbox;
    private final RefundCreator refunds;

    public PaymentTransitions(Locks locks, PaymentStore payments, BookingFlagStore flags, OutboxWriter outbox,
                              RefundCreator refunds) {
        this.locks = locks;
        this.payments = payments;
        this.flags = flags;
        this.outbox = outbox;
        this.refunds = refunds;
    }

    /** The idempotency key of the one charge of a booking. */
    public static String chargeKey(UUID bookingId) {
        return "booking:" + bookingId + ":charge";
    }

    /** Back-off of the next attempt: slow after a 409 (a conflict does not clear by itself), else checkout pace. */
    public static Duration retryDelay(int attempt, ProviderAnswer answer) {
        boolean conflict = answer instanceof Uncertain u && u.code() != null && u.code().startsWith("409");
        Backoff backoff = conflict ? Backoff.SLOW : Backoff.CHECKOUT;
        return backoff.delay(Math.min(Math.max(attempt, 0), 30), ThreadLocalRandom.current().nextDouble());
    }

    // ---- the worker's gates -------------------------------------------------------------------------------

    /** The machine's tick for a payment, read without locks: the worker decides what to query from it. */
    public Optional<Tick> tick(UUID paymentId, boolean leaseExpired) {
        return payments.work(paymentId).map(w -> {
            PaymentContext ctx = context(w, leaseExpired);
            return new Tick(w, PaymentMachine.decide(w.status(), PaymentTrigger.WORKER_TICK, ctx), ctx);
        });
    }

    /** INITIATED: P8 when the booking is closed or pay_by passed, else P2 and the request to send. */
    @Transactional
    public Charge startCharge(UUID paymentId) {
        PaymentWork w = lock(paymentId);
        if (w.status() != PaymentStatus.INITIATED) {
            return new Charge.Skip();
        }
        PaymentContext ctx = context(w, false);
        Decision decision = PaymentMachine.decide(w.status(), PaymentTrigger.WORKER_TICK, ctx);
        if (decision.action() != Decision.Action.MOVE) {
            return new Charge.Skip();
        }
        if ("P8".equals(decision.id())) {
            String code = ctx.bookingFlagged() ? "BOOKING_CLOSED" : "PAY_BY_EXPIRED";
            if (!payments.toFailed(decision, w, code)) {
                throw new IllegalStateException("payment changed under its lock");
            }
            outbox.add(PaymentEvents.failed(w.paymentId(), w.bookingId(), code, null), PaymentEvents.TOPIC,
                    w.paymentId().toString());
            return new Charge.Closed();
        }
        Optional<String> token = payments.cardToken(paymentId);
        if (token.isEmpty()) {
            LOG.atError().addKeyValue("paymentId", paymentId).addKeyValue("alert", true)
                    .log("payment has no card token: nothing can be charged");
            return new Charge.Skip();
        }
        if (!payments.toCapturePending(decision, w)) {
            throw new IllegalStateException("payment changed under its lock");
        }
        return new Charge.Send(chargeKey(w.bookingId()), request(w, token.get()));
    }

    /**
     * UNKNOWN, after the provider said it has no such payment: the request to resend with the same key, but only
     * while {@code now < pay_by}, the booking has no flag, and the payment is neither terminal nor mismatched.
     * The check runs under the booking lock, the one the flag writer takes, so a charge is never sent for a
     * booking that was compensated before this read.
     */
    @Transactional
    public Optional<Charge.Send> resendGate(UUID paymentId) {
        PaymentWork w = lock(paymentId);
        PaymentContext ctx = context(w, false);
        if (w.status() != PaymentStatus.UNKNOWN || ctx.mismatched() || ctx.payByPassed() || ctx.bookingFlagged()) {
            return Optional.empty();
        }
        return payments.cardToken(paymentId).map(t -> new Charge.Send(chargeKey(w.bookingId()), request(w, t)));
    }

    /** CAPTURE_PENDING whose worker lease expired: the provider call may have gone out, so P4. */
    @Transactional
    public Applied expireLease(UUID paymentId) {
        PaymentWork w = lock(paymentId);
        PaymentContext ctx = context(w, true);
        Decision decision = PaymentMachine.decide(w.status(), PaymentTrigger.WORKER_TICK, ctx);
        if (decision.action() == Decision.Action.MOVE && "P4".equals(decision.id())) {
            return toUnknown(decision, w, null);
        }
        return new Applied(w.status(), w.status(), decision);
    }

    // ---- applying an answer -------------------------------------------------------------------------------

    /**
     * Maps the provider's answer to a trigger, asks the machine and applies the decision. A create response
     * ({@link Via#CREATE}) at most reaches CAPTURED; only a status query or resolve that shows a matched posted
     * payment settles it. A lost race on the {@code version} guard re-reads and decides again.
     */
    @Transactional
    public Applied apply(UUID paymentId, ProviderAnswer answer, Via via) {
        UUID bookingId = payments.bookingOf(paymentId)
                .orElseThrow(() -> new IllegalArgumentException("no such payment"));
        locks.booking(bookingId);
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            PaymentWork w = payments.lockWork(paymentId).orElseThrow();
            try (var c = MDC.putCloseable(CorrelationFilter.CORRELATION_ID, w.correlationId());
                 var t = MDC.putCloseable(CorrelationFilter.TRACE_ID, w.traceId())) {
                return applyOnce(w, answer, via);
            } catch (VersionRace race) {
                continue;                                          // re-read and decide again
            }
        }
        throw new IllegalStateException("payment changed under its lock");
    }

    private Applied applyOnce(PaymentWork w, ProviderAnswer answer, Via via) {
        PaymentContext ctx = context(w, false);
        PaymentTrigger trigger = switch (answer) {
            case Succeeded s -> switch (match(w, s.p())) {
                case MATCH -> via == Via.CREATE ? PaymentTrigger.ANSWER_SUCCEEDED : PaymentTrigger.POSTED_MATCHED;
                case WRONG_AMOUNT -> PaymentTrigger.POSTED_WRONG_AMOUNT;
                case OTHER -> PaymentTrigger.POSTED_OTHER_MISMATCH;
            };
            case Processing p -> !ours(w, p.p()) ? PaymentTrigger.POSTED_OTHER_MISMATCH
                    : p.p().attention() ? PaymentTrigger.ATTENTION : PaymentTrigger.ANSWER_PROCESSING;
            // P5 abandons the payment: a failed object that is not ours (reference, payment id) is only an alert
            case NoMoney n -> n.source() != null && !ours(w, n.source()) ? PaymentTrigger.POSTED_OTHER_MISMATCH
                    : PaymentTrigger.ANSWER_NO_MONEY;
            case Uncertain u -> PaymentTrigger.ANSWER_UNCERTAIN;
            case NotFound n -> null;
        };
        if (trigger == null) {
            // Not a trigger of the grid: the worker decides between resend and resolve. Nothing changes here.
            if (w.status() == PaymentStatus.CAPTURED || w.status() == PaymentStatus.SETTLED) {
                LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("alert", true)
                        .log("provider has no record of a captured payment");
            }
            return new Applied(w.status(), w.status(), new Decision(Decision.Action.STALE, "", Decision.Effect.NONE));
        }
        Decision decision = PaymentMachine.decide(w.status(), trigger, ctx);
        return switch (decision.action()) {
            case MOVE -> move(decision, w, answer);
            case FLAG, QUARANTINE -> effect(decision, w, answer);
            case IMPOSSIBLE -> {
                LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("state", w.status())
                        .addKeyValue("trigger", trigger).addKeyValue("alert", true)
                        .log("impossible provider answer for the payment state");
                yield unchanged(w, decision);
            }
            case STALE, REJECT -> {
                if (answer instanceof Uncertain u && u.alert()) {
                    LOG.atWarn().addKeyValue("paymentId", w.paymentId()).addKeyValue("code", u.code())
                            .addKeyValue("alert", true).log("uncertain provider answer");
                }
                yield unchanged(w, decision);
            }
        };
    }

    private Applied move(Decision decision, PaymentWork w, ProviderAnswer answer) {
        return switch (decision.id()) {
            case "P3" -> {
                ProviderPayment p = ((Succeeded) answer).p();
                require(payments.toCaptured(decision, w, p.paymentId(), p.ledgerTransactionId()));
                outbox.add(PaymentEvents.captured(w.row(), null), PaymentEvents.TOPIC, w.paymentId().toString());
                yield new Applied(w.status(), PaymentStatus.CAPTURED, decision);
            }
            case "P4" -> toUnknown(decision, w, answer);
            case "P5" -> {
                String code = failureCode(((NoMoney) answer).code());
                require(payments.toFailed(decision, w, code));
                outbox.add(PaymentEvents.failed(w.paymentId(), w.bookingId(), code, null), PaymentEvents.TOPIC,
                        w.paymentId().toString());
                yield new Applied(w.status(), PaymentStatus.FAILED, decision);
            }
            case "P6", "P7" -> settle(decision, w, ((Succeeded) answer).p());
            default -> {
                // TODO(Task 26: P9, Task 27: P10): both create the refund in this transaction, under these locks.
                LOG.atError().addKeyValue("alert", true).addKeyValue("paymentId", w.paymentId()).addKeyValue("transition", decision.id())
                        .log("transition is applied by the webhook path, left unchanged");
                yield unchanged(w, decision);
            }
        };
    }

    private Applied toUnknown(Decision decision, PaymentWork w, ProviderAnswer answer) {
        Duration delay = retryDelay(w.retryCount(), answer);
        require(payments.toUnknown(decision, w, delay));
        outbox.add(PaymentEvents.outcomeUnknown(w.paymentId(), w.bookingId(), null), PaymentEvents.TOPIC,
                w.paymentId().toString());
        boolean alert = answer instanceof Uncertain u && u.alert();
        LOG.atWarn().addKeyValue("paymentId", w.paymentId()).addKeyValue("alert", alert)
                .log("payment outcome unknown, will query the provider");
        return new Applied(w.status(), PaymentStatus.UNKNOWN, decision);
    }

    private Applied settle(Decision decision, PaymentWork w, ProviderPayment p) {
        String via = "STATUS_QUERY";
        require(payments.toSettled(decision, w, via, p.paymentId(), p.ledgerTransactionId()));
        if ("P6".equals(decision.id())) {
            outbox.add(PaymentEvents.captured(w.row(), null), PaymentEvents.TOPIC, w.paymentId().toString());
        }
        outbox.add(PaymentEvents.ledgerPosted(w.row(), p.ledgerTransactionId(), via, null), PaymentEvents.TOPIC,
                w.paymentId().toString());
        outbox.add(PaymentEvents.settled(w.row(), p.ledgerTransactionId(), false, null), PaymentEvents.TOPIC,
                w.paymentId().toString());
        if (w.row().refundOnSettle()) {
            // The booking was already closed: the 100% refund is created in this transaction, under these locks.
            PaymentWork settled = payments.lockWork(w.paymentId()).orElseThrow();
            refunds.create(settled.row(), RefundCommand.full(w.bookingId(), OwedRefunds.TRIGGER, EventContext.NONE));
        }
        return new Applied(w.status(), PaymentStatus.SETTLED, decision);
    }

    private Applied effect(Decision decision, PaymentWork w, ProviderAnswer answer) {
        switch (decision.effect()) {
            case ESCALATE -> {
                require(payments.escalate(decision, w, "PROVIDER_ATTENTION"));
                LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("alert", true)
                        .log("provider asks for attention on a payment");
            }
            case VERIFY_P10 -> {
                require(payments.verifyDue(decision, w));
                LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("alert", true)
                        .log("provider reports another amount or currency: verifying (P10 is applied by the webhook path)");
            }
            case ALERT -> LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("alert", true)
                    .log("provider answer does not match the payment");
            default -> {
                // QUERY and the refund effects belong to other triggers
            }
        }
        return unchanged(w, decision);
    }

    private static Applied unchanged(PaymentWork w, Decision decision) {
        return new Applied(w.status(), w.status(), decision);
    }

    private static void require(boolean written) {
        if (!written) {
            throw new VersionRace();
        }
    }

    /** A zero-row update: the caller re-reads the row and decides again. */
    private static final class VersionRace extends RuntimeException {
        VersionRace() {
            super("payment changed under its lock", null, false, false);
        }
    }

    // ---- facts ------------------------------------------------------------------------------------------------

    private PaymentWork lock(UUID paymentId) {
        UUID bookingId = payments.bookingOf(paymentId).orElseThrow(() -> new IllegalArgumentException("no such payment"));
        locks.booking(bookingId);                                  // always first
        return payments.lockWork(paymentId).orElseThrow();
    }

    private PaymentContext context(PaymentWork w, boolean leaseExpired) {
        Instant now = payments.dbNow();
        boolean grace = w.capturedAt() != null && !now.isBefore(w.capturedAt().plus(GRACE));
        return new PaymentContext("MISMATCH".equals(w.row().escalationReason()), !now.isBefore(w.row().payBy()),
                flags.exists(w.bookingId()), leaseExpired, grace);
    }

    /** The provider object is about this booking and, once known, this provider payment. */
    private static boolean ours(PaymentWork w, ProviderPayment p) {
        return w.bookingId().toString().equals(p.reference())
                && (w.providerPaymentId() == null || p.paymentId() == null || w.providerPaymentId().equals(p.paymentId()));
    }

    /** RFC 0002 5.2 match: reference, ids and a ledger transaction first, then amount and currency. */
    private static Match match(PaymentWork w, ProviderPayment p) {
        boolean other = !w.bookingId().toString().equals(p.reference()) || p.paymentId() == null
                || p.ledgerTransactionId() == null
                || (w.providerPaymentId() != null && !w.providerPaymentId().equals(p.paymentId()))
                || (w.row().ledgerTxnId() != null && !w.row().ledgerTxnId().equals(p.ledgerTransactionId()));
        if (other) {
            return Match.OTHER;
        }
        boolean amount = p.amountMinor() != w.row().amountPaise() || !PaymentCreator.CURRENCY.equals(p.currency());
        return amount ? Match.WRONG_AMOUNT : Match.MATCH;
    }

    private CreateProviderPayment request(PaymentWork w, String cardToken) {
        String cause = payments.initiatedEventId(w.paymentId()).orElse(w.correlationId());
        return new CreateProviderPayment(w.bookingId().toString(), w.row().amountPaise(), PaymentCreator.CURRENCY,
                cardToken, w.row().payBy(), Map.of("bookingId", w.bookingId().toString(),
                        "correlationId", w.correlationId(), "causationId", cause, "traceId", w.traceId()));
    }

    /** Provider codes are free text; the event schema wants a short token. */
    static String failureCode(String code) {
        String clean = code == null ? "" : code.replaceAll("[^A-Za-z0-9_.:-]", "_");
        if (clean.isEmpty()) {
            return "FAILED";
        }
        return clean.length() > 128 ? clean.substring(0, 128) : clean;
    }
}
