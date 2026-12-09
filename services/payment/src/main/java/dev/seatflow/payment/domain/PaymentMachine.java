package dev.seatflow.payment.domain;

import static dev.seatflow.payment.domain.Decision.flag;
import static dev.seatflow.payment.domain.Decision.impossible;
import static dev.seatflow.payment.domain.Decision.move;
import static dev.seatflow.payment.domain.Decision.quarantine;
import dev.seatflow.payment.domain.Decision.Effect;
import static dev.seatflow.payment.domain.Decision.stale;

import java.util.Map;

/** The payment grid of RFC 0002 section 5.2, as a pure function. Payment status changes only through it. */
public final class PaymentMachine {

    private static final Decision[][] GRID = new Decision[PaymentStatus.values().length][PaymentTrigger.values().length];

    private static final Map<String, PaymentStatus> TARGETS = Map.of(
            "P2", PaymentStatus.CAPTURE_PENDING, "P3", PaymentStatus.CAPTURED, "P4", PaymentStatus.UNKNOWN,
            "P5", PaymentStatus.FAILED, "P6", PaymentStatus.SETTLED, "P7", PaymentStatus.SETTLED,
            "P8", PaymentStatus.FAILED, "P9", PaymentStatus.SETTLED, "P10", PaymentStatus.CAPTURED);

    // State order of every row: INITIATED, CAPTURE_PENDING, UNKNOWN, CAPTURED, SETTLED, FAILED.
    static {
        row(PaymentTrigger.ANSWER_SUCCEEDED, impossible(), move("P3"), move("P3"), stale(), stale(), impossible());
        row(PaymentTrigger.ANSWER_PROCESSING, impossible(), move("P4"), stale(), stale(), stale(), impossible());
        row(PaymentTrigger.ANSWER_UNCERTAIN, stale(), move("P4"), stale(), stale(), stale(), stale());
        row(PaymentTrigger.ANSWER_NO_MONEY, move("P5"), move("P5"), move("P5"), impossible(), impossible(), stale());
        row(PaymentTrigger.POSTED_MATCHED, impossible(), move("P6"), move("P6"), move("P7"), stale(), move("P9"));
        row(PaymentTrigger.POSTED_WRONG_AMOUNT, quarantine(Effect.ALERT), quarantine(Effect.VERIFY_P10),
                quarantine(Effect.VERIFY_P10), quarantine(Effect.VERIFY_P10), quarantine(Effect.ALERT), quarantine(Effect.VERIFY_P10));
        row(PaymentTrigger.POSTED_OTHER_MISMATCH, quarantine(Effect.ALERT), quarantine(Effect.ALERT), quarantine(Effect.ALERT),
                quarantine(Effect.ALERT), quarantine(Effect.ALERT), quarantine(Effect.ALERT));
        row(PaymentTrigger.ATTENTION, impossible(), move("P4"), flag(Effect.ESCALATE), flag(Effect.ESCALATE), impossible(),
                flag(Effect.ESCALATE));
        row(PaymentTrigger.BOOKING_COMPENSATING, move("P8"), flag(Effect.SET_REFUND_ON_SETTLE),
                flag(Effect.SET_REFUND_ON_SETTLE_AND_RESOLVE), flag(Effect.SET_REFUND_ON_SETTLE), flag(Effect.CREATE_REFUND_R1), stale());
        row(PaymentTrigger.BOOKING_ENDED, move("P8"), flag(Effect.SET_REFUND_ON_SETTLE), flag(Effect.SET_REFUND_ON_SETTLE_AND_RESOLVE),
                flag(Effect.SET_REFUND_ON_SETTLE), stale(), stale());
        row(PaymentTrigger.REFUND_REQUESTED, impossible(), impossible(), impossible(), impossible(),
                flag(Effect.CREATE_REFUND_R1), impossible());
    }

    private PaymentMachine() {
    }

    private static void row(PaymentTrigger trigger, Decision... cells) {
        if (trigger == PaymentTrigger.WORKER_TICK) {
            throw new IllegalStateException("the tick is context-dependent");
        }
        if (cells.length != PaymentStatus.values().length) {
            throw new IllegalStateException("row " + trigger + " has " + cells.length + " cells");
        }
        for (int state = 0; state < cells.length; state++) {
            GRID[state][trigger.ordinal()] = cells[state];
        }
    }

    /**
     * The decision for one trigger. A mismatched payment (P10) ignores every trigger. The worker tick is
     * resolved here from the context: an INITIATED payment past pay_by or on a flagged booking goes to P8,
     * never P2, so a card is not charged after compensation.
     */
    public static Decision decide(PaymentStatus state, PaymentTrigger trigger, PaymentContext ctx) {
        if (ctx.mismatched()) {
            return stale();
        }
        if (trigger == PaymentTrigger.WORKER_TICK) {
            return switch (state) {
                case INITIATED -> move(ctx.payByPassed() || ctx.bookingFlagged() ? "P8" : "P2");
                case CAPTURE_PENDING -> ctx.leaseExpired() ? move("P4") : stale();
                case UNKNOWN -> flag(Effect.QUERY);
                case CAPTURED -> ctx.graceElapsed() ? flag(Effect.QUERY) : stale();
                case SETTLED, FAILED -> stale();
            };
        }
        return GRID[state.ordinal()][trigger.ordinal()];
    }

    /** The status a MOVE with this transition id leads to. */
    public static PaymentStatus target(String transitionId) {
        PaymentStatus target = TARGETS.get(transitionId);
        if (target == null) {
            throw new IllegalArgumentException("no single target for " + transitionId);
        }
        return target;
    }
}
