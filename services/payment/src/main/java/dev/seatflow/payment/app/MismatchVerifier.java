package dev.seatflow.payment.app;

import dev.seatflow.payment.app.Matcher.Match;
import dev.seatflow.payment.app.PaymentTransitions.Via;
import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.PaymentMachine;
import dev.seatflow.payment.domain.PaymentTrigger;
import dev.seatflow.payment.provider.ProviderAnswer;
import dev.seatflow.payment.provider.ProviderAnswer.Succeeded;
import dev.seatflow.payment.provider.ProviderClient;
import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.PaymentWork;
import dev.seatflow.platform.outbox.OutboxWriter;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.work.Backoff;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The verifying status query of D15 (RFC 0002 5.2). A webhook that shows another amount or currency than expected is
 * quarantined and gives the payment a {@code verify_due_at}; this sweep claims those payments, asks the provider by
 * reference (authenticated, outside any transaction) and decides:
 * <ul>
 *   <li>unreachable, not found, still processing or contradictory: try again later with back-off. Nothing is
 *       refunded and nothing is settled on an answer that is not clear.</li>
 *   <li>a matching posted record: P6, P7 or P9 through {@link SettlementService}; the bad webhook stays alerted.</li>
 *   <li>the same wrong amount or currency: P10 in one transaction, refunding exactly what was posted.</li>
 * </ul>
 */
@Component
public class MismatchVerifier {

    static final Duration LEASE = Duration.ofSeconds(30);
    /** Inconclusive verifications (no record, processing, failed) tolerated before the payment is escalated. */
    static final int MAX_INCONCLUSIVE = 20;
    private static final Logger LOG = LoggerFactory.getLogger(MismatchVerifier.class);

    private final PaymentStore payments;
    private final Locks locks;
    private final ProviderClient provider;
    private final SettlementService settlement;
    private final RefundCreator refunds;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final String owner = "verifier-" + UUID.randomUUID();

    public MismatchVerifier(PaymentStore payments, Locks locks, ProviderClient provider, SettlementService settlement,
                            RefundCreator refunds, OutboxWriter outbox, PlatformTransactionManager tm) {
        this.payments = payments;
        this.locks = locks;
        this.provider = provider;
        this.settlement = settlement;
        this.refunds = refunds;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(tm);
    }

    /** One pass over the payments whose verification is due. Returns how many were looked at. */
    public int sweep(int limit) {
        List<UUID> claimed = payments.claimVerifyDue(owner, LEASE, limit);
        for (UUID id : claimed) {
            verify(id);
        }
        return claimed.size();
    }

    private void verify(UUID id) {
        PaymentWork w = payments.work(id).orElse(null);
        if (w == null) {
            return;
        }
        try (var c = MDC.putCloseable(CorrelationFilter.CORRELATION_ID, w.correlationId());
             var t = MDC.putCloseable(CorrelationFilter.TRACE_ID, w.traceId())) {
            if (!payments.extendLease(id, owner, LEASE)) {
                return;                                        // lease lost: the new holder verifies
            }
            ProviderAnswer answer = provider.byReference(w.bookingId().toString());
            tx.executeWithoutResult(s -> resolve(id, answer));
        } catch (RuntimeException e) {
            LOG.atError().addKeyValue("paymentId", id).setCause(e).log("verification failed, will retry");
            payments.rescheduleVerify(id, owner, delay(w.retryCount()));
        }
    }

    private void resolve(UUID paymentId, ProviderAnswer answer) {
        UUID bookingId = payments.bookingOf(paymentId).orElseThrow();
        locks.booking(bookingId);                              // always first, then the row
        PaymentWork w = payments.lockWork(paymentId).orElseThrow();
        if ("MISMATCH".equals(w.row().escalationReason())) {
            payments.clearVerify(paymentId);                   // already decided
            return;
        }
        if (!(answer instanceof Succeeded s)) {
            // unreachable (Uncertain), no record yet (NotFound), processing or failed: not a clear answer, never a refund
            if (w.retryCount() >= MAX_INCONCLUSIVE) {
                escalate(w, "VERIFY_INCONCLUSIVE", "verification never got a conclusive answer");
                return;
            }
            LOG.atWarn().addKeyValue("paymentId", paymentId).addKeyValue("answer", answer.getClass().getSimpleName())
                    .addKeyValue("attempt", w.retryCount()).log("verification query is not conclusive, will retry");
            payments.rescheduleVerify(paymentId, owner, delay(w.retryCount()));
            return;
        }
        ProviderPayment p = s.p();
        switch (Matcher.match(w, p)) {
            case MATCHED -> {
                settlement.settle(w, p, Via.STATUS_QUERY);
                payments.clearVerify(paymentId);
            }
            case WRONG_AMOUNT -> mismatch(w, p);
            case OTHER -> escalate(w, "MISMATCH_OTHER",
                    "verification found a record that is not this payment's: left for manual action");
        }
    }

    /** P10, if the machine allows it for this state: the refund of exactly the posted amount in the same transaction. */
    private void mismatch(PaymentWork w, ProviderPayment p) {
        Decision decision = PaymentMachine.decide(w.status(), PaymentTrigger.POSTED_WRONG_AMOUNT,
                SettlementService.postedContext(w));
        boolean refundable = p.amountMinor() > 0 && p.currency() != null && p.currency().matches("[A-Z]{3}");
        if (decision.action() != Decision.Action.QUARANTINE || decision.effect() != Decision.Effect.VERIFY_P10
                || !refundable) {
            escalate(w, "MISMATCH_UNREFUNDABLE", "wrong amount or currency posted: left for manual action");
            return;
        }
        if (!payments.toMismatched(decision, w, p.paymentId(), p.ledgerTransactionId(), p.amountMinor(),
                p.currency())) {
            throw new IllegalStateException("payment changed under its lock");
        }
        PaymentWork mismatched = payments.lockWork(w.paymentId()).orElseThrow();
        outbox.add(PaymentEvents.mismatched(mismatched.row(), p.ledgerTransactionId(), p.amountMinor(), p.currency(),
                null), PaymentEvents.TOPIC, w.paymentId().toString());
        refunds.create(mismatched.row(), new RefundCommand(w.bookingId(), RefundCommand.Basis.MISMATCH, null, null,
                SettlementService.SYSTEM, EventContext.NONE));
        LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("bookingId", w.bookingId())
                .addKeyValue("expectedPaise", w.row().amountPaise()).addKeyValue("postedPaise", p.amountMinor())
                .addKeyValue("postedCurrency", p.currency()).addKeyValue("alert", "PAYMENT_MISMATCH")
                .log("the provider posted another amount or currency: refunding exactly what was posted");
    }

    /** Durable, listable record that a human must look at this payment (RFC 0002 K10); ends the verification. */
    private void escalate(PaymentWork w, String reason, String message) {
        Decision decision = PaymentMachine.decide(w.status(), PaymentTrigger.POSTED_OTHER_MISMATCH,
                SettlementService.postedContext(w));
        payments.escalateManual(decision, w.paymentId(), reason);
        LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("state", w.status())
                .addKeyValue("reason", reason).addKeyValue("alert", true).log(message);
    }

    private static Duration delay(int attempt) {
        return Backoff.SLOW.delay(Math.min(Math.max(attempt, 0), 30), ThreadLocalRandom.current().nextDouble());
    }
}
