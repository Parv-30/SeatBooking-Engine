package dev.seatflow.payment.app;

import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.PaymentStatus;
import dev.seatflow.payment.domain.RefundMachine;
import dev.seatflow.payment.store.PaymentRow;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.RefundStore;
import dev.seatflow.platform.inbox.ImpossibleEventException;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * R1 and R8 of RFC 0002 5.3. Runs inside the caller's transaction, which holds the booking advisory lock and
 * {@code SELECT ... FOR UPDATE} on the payment row, so concurrent creations for one payment serialise. Amounts are
 * recomputed here and never trusted; a request that cannot be honoured is still recorded (R8), because the
 * customer's money is owed. Money is integer paise.
 */
@Service
public class RefundCreator {

    private static final Logger LOG = LoggerFactory.getLogger(RefundCreator.class);

    private final PaymentStore payments;
    private final RefundStore refunds;
    private final OutboxWriter outbox;

    public RefundCreator(PaymentStore payments, RefundStore refunds, OutboxWriter outbox) {
        this.payments = payments;
        this.refunds = refunds;
        this.outbox = outbox;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public RefundOutcome create(PaymentRow p, RefundCommand cmd) {
        if (!p.bookingId().equals(cmd.bookingId())) {
            throw new IllegalArgumentException("refund command is for another booking");
        }
        if (refunds.findByBooking(cmd.bookingId()).isPresent()) {
            return RefundOutcome.EXISTS;                           // before any cap check
        }
        boolean mismatch = cmd.basis() == RefundCommand.Basis.MISMATCH;
        if (!mismatch && p.status() != PaymentStatus.SETTLED) {
            throw new ImpossibleEventException("refund requested for a payment in state " + p.status());
        }
        if (mismatch && p.postedPaise() == null) {
            throw new ImpossibleEventException("mismatch refund without a posted amount");
        }
        if (mismatch && !PaymentCreator.CURRENCY.equals(p.postedCurrency())) {
            // The provider is INR-only: money posted in another currency cannot be sent back through it. The
            // customer is still owed it, so the refund is recorded and escalated for manual action.
            UUID id = UUID.randomUUID();
            refunds.insert(RefundMachine.created(true), id, p.paymentId(), p.bookingId(), p.postedPaise(), null, 0, 0,
                    null, cmd.trigger(), "REJECTED_CURRENCY");
            outbox.add(PaymentEvents.refundFailedEscalated(id, p, "REJECTED_CURRENCY",
                    cmd.ctx() == null ? null : cmd.ctx().causationId()), PaymentEvents.TOPIC, p.paymentId().toString());
            LOG.atError().addKeyValue("alert", "REFUND_REJECTED").addKeyValue("bookingId", p.bookingId())
                    .addKeyValue("paymentId", p.paymentId()).addKeyValue("reason", "REJECTED_CURRENCY")
                    .log("posted currency cannot be refunded by the provider: refund escalated for manual action");
            return RefundOutcome.REJECTED;
        }
        if (cmd.basis() == RefundCommand.Basis.POLICY && (cmd.slabPercent() == null || cmd.slabPercent() < 0
                || cmd.slabPercent() > 100 || cmd.requestedPaise() == null || cmd.requestedPaise() < 0)) {
            throw new IllegalArgumentException("a policy refund needs a slab of 0..100 and a requested amount");
        }
        long ceiling = Objects.requireNonNullElse(p.postedPaise(), p.amountPaise());
        long available = ceiling - p.refundedPaise() - p.refundReservedPaise();
        long computed = switch (cmd.basis()) {
            case POLICY -> Math.multiplyExact(p.amountPaise(), (long) cmd.slabPercent()) / 100;
            case FULL -> available;
            case MISMATCH -> p.postedPaise();
        };
        boolean policy = cmd.basis() == RefundCommand.Basis.POLICY;
        boolean badAmount = policy && cmd.requestedPaise() != computed;
        if (computed == 0 && !badAmount) {
            return RefundOutcome.NOTHING;
        }
        boolean overCap = computed > available;
        long fee = policy ? p.amountPaise() - computed : 0;
        Integer slab = policy ? cmd.slabPercent() : cmd.basis() == RefundCommand.Basis.FULL ? Integer.valueOf(100) : null;
        UUID id = UUID.randomUUID();
        String cause = cmd.ctx() == null ? null : cmd.ctx().causationId();
        if (!badAmount && !overCap) {
            payments.reserve(p.paymentId(), computed);
            refunds.insert(RefundMachine.created(false), id, p.paymentId(), p.bookingId(), computed, cmd.requestedPaise(),
                    computed, fee, slab, cmd.trigger(), null);
            outbox.add(PaymentEvents.refundCreated(id, p, computed, cause), PaymentEvents.TOPIC,
                    p.paymentId().toString());
            return RefundOutcome.CREATED;
        }
        long reserve = Math.max(0, Math.min(computed, available));
        if (reserve > 0) {
            payments.reserve(p.paymentId(), reserve);
        }
        String reason = badAmount ? "REJECTED_AMOUNT" : "REJECTED_CAP";
        Decision rejected = RefundMachine.created(true);
        // The amount is Payment's own recomputation, never the requested value (RFC 0002 5.3 step 4).
        refunds.insert(rejected, id, p.paymentId(), p.bookingId(), computed, cmd.requestedPaise(), reserve, fee, slab,
                cmd.trigger(), reason);
        outbox.add(PaymentEvents.refundRejected(id, p, reason, computed, cmd.requestedPaise(), cause),
                PaymentEvents.TOPIC, p.paymentId().toString());
        LOG.atError().addKeyValue("alert", "REFUND_REJECTED").addKeyValue("bookingId", p.bookingId())
                .addKeyValue("paymentId", p.paymentId()).addKeyValue("reason", reason)
                .addKeyValue("computedPaise", computed).addKeyValue("requestedPaise", cmd.requestedPaise())
                .log("refund recorded as FAILED_ESCALATED at creation");
        return RefundOutcome.REJECTED;
    }
}
