package dev.seatflow.payment.app;

import dev.seatflow.payment.app.PaymentTransitions.Applied;
import dev.seatflow.payment.app.PaymentTransitions.Via;
import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.PaymentContext;
import dev.seatflow.payment.domain.PaymentMachine;
import dev.seatflow.payment.domain.PaymentStatus;
import dev.seatflow.payment.domain.PaymentTrigger;
import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.PaymentWork;
import dev.seatflow.platform.outbox.OutboxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * P6, P7 and P9 of RFC 0002 5.2: a matched posted record settles the payment (project-rules.md invariant 2). The caller
 * holds the booking advisory lock and the payment row lock and has already matched the record; both the webhook and
 * the status query end here, so a payment settles one way whoever noticed first. In one transaction it records the
 * ledger transaction and the source ({@code settled_via}), drops the card token, publishes the events through the
 * outbox and, when a refund is owed (P9, or a booking closed meanwhile), creates the 100% refund.
 */
@Service
public class SettlementService {

    /** The trigger of refunds the system itself decides (RFC 0002 7.4). */
    static final String SYSTEM = "SYSTEM";
    private static final Logger LOG = LoggerFactory.getLogger(SettlementService.class);

    private final PaymentStore payments;
    private final OutboxWriter outbox;
    private final RefundCreator refunds;

    public SettlementService(PaymentStore payments, OutboxWriter outbox, RefundCreator refunds) {
        this.payments = payments;
        this.outbox = outbox;
        this.refunds = refunds;
    }

    /** The facts a posted-record trigger depends on: only whether the payment is already mismatched (P10). */
    static PaymentContext postedContext(PaymentWork w) {
        return new PaymentContext("MISMATCH".equals(w.row().escalationReason()), false, false, false, false);
    }

    /** The payment's own answer to "a matched record arrived": P6, P7, P9, or nothing for SETTLED or a mismatch. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Applied settle(PaymentWork w, ProviderPayment r, Via via) {
        Decision decision = PaymentMachine.decide(w.status(), PaymentTrigger.POSTED_MATCHED, postedContext(w));
        if (decision.action() == Decision.Action.MOVE) {
            return applyMove(decision, w, r, via);
        }
        if (decision.action() == Decision.Action.IMPOSSIBLE) {
            LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("state", w.status())
                    .addKeyValue("alert", true).log("posted record for a payment that cannot have one");
        }
        return new Applied(w.status(), w.status(), decision);
    }

    /** Applies P6, P7 or P9, already decided by the machine. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Applied applyMove(Decision decision, PaymentWork w, ProviderPayment p, Via via) {
        String source = via == Via.WEBHOOK ? "WEBHOOK" : "STATUS_QUERY";
        boolean forced = "P9".equals(decision.id());
        if (!payments.toSettled(decision, w, source, p.paymentId(), p.ledgerTransactionId())) {
            throw new PaymentTransitions.VersionRace();
        }
        if ("P6".equals(decision.id())) {
            outbox.add(PaymentEvents.captured(w.row(), null), PaymentEvents.TOPIC, w.paymentId().toString());
        }
        outbox.add(PaymentEvents.ledgerPosted(w.row(), p.ledgerTransactionId(), source, null), PaymentEvents.TOPIC,
                w.paymentId().toString());
        outbox.add(PaymentEvents.settled(w.row(), p.ledgerTransactionId(), forced, null), PaymentEvents.TOPIC,
                w.paymentId().toString());
        if (forced) {
            LOG.atError().addKeyValue("paymentId", w.paymentId()).addKeyValue("bookingId", w.bookingId())
                    .addKeyValue("alert", "SETTLED_AFTER_FAILED")
                    .log("a matched posted record arrived for a FAILED payment: money moved, refunding in full");
        }
        PaymentWork settled = payments.lockWork(w.paymentId()).orElseThrow();
        if (settled.row().refundOnSettle()) {
            // The booking was already closed (or the payment had failed): the 100% refund is created in this
            // transaction, under the caller's locks.
            // P9 is the system's own decision (SYSTEM); a booking that closed meanwhile is the compensation case
            // BookingEventConsumer and OwedRefunds label COMPENSATION, so the audit trail names it one way.
            refunds.create(settled.row(), RefundCommand.full(w.bookingId(), forced ? SYSTEM : OwedRefunds.TRIGGER,
                    EventContext.NONE));
        }
        return new Applied(w.status(), PaymentStatus.SETTLED, decision);
    }
}
