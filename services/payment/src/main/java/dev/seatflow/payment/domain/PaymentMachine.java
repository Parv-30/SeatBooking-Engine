package dev.seatflow.payment.domain;

import static dev.seatflow.payment.domain.Decision.flag;
import static dev.seatflow.payment.domain.Decision.impossible;
import static dev.seatflow.payment.domain.Decision.move;
import static dev.seatflow.payment.domain.Decision.quarantine;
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
        row(PaymentTrigger.WORKER_TICK, move("P2|P8"), move("P4"), flag("query"), flag("query"), stale(), stale());
        row(PaymentTrigger.ANSWER_SUCCEEDED, impossible(), move("P3"), move("P3"), stale(), stale(), impossible());
        row(PaymentTrigger.ANSWER_PROCESSING, impossible(), move("P4"), stale(), stale(), stale(), impossible());
        row(PaymentTrigger.ANSWER_UNCERTAIN, stale(), move("P4"), stale(), stale(), stale(), stale());
        row(PaymentTrigger.ANSWER_NO_MONEY, move("P5"), move("P5"), move("P5"), impossible(), impossible(), stale());
        row(PaymentTrigger.POSTED_MATCHED, impossible(), move("P6"), move("P6"), move("P7"), stale(), move("P9"));
        row(PaymentTrigger.POSTED_WRONG_AMOUNT, quarantine("alert"), quarantine("verify:P10"),
                quarantine("verify:P10"), quarantine("verify:P10"), quarantine("alert"), quarantine("verify:P10"));
        row(PaymentTrigger.POSTED_OTHER_MISMATCH, quarantine("alert"), quarantine("alert"), quarantine("alert"),
                quarantine("alert"), quarantine("alert"), quarantine("alert"));
        row(PaymentTrigger.ATTENTION, impossible(), move("P4"), flag("escalate"), flag("escalate"), impossible(),
                flag("escalate"));
        row(PaymentTrigger.BOOKING_COMPENSATING, move("P8"), flag("refund_on_settle"),
                flag("refund_on_settle+resolve"), flag("refund_on_settle"), flag("refund:R1"), stale());
        row(PaymentTrigger.BOOKING_ENDED, move("P8"), flag("refund_on_settle"), flag("refund_on_settle+resolve"),
                flag("refund_on_settle"), stale(), stale());
        row(PaymentTrigger.REFUND_REQUESTED, impossible(), impossible(), impossible(), impossible(),
                flag("refund:R1"), impossible());
    }

    private PaymentMachine() {
    }

    private static void row(PaymentTrigger trigger, Decision... cells) {
        if (cells.length != PaymentStatus.values().length) {
            throw new IllegalStateException("row " + trigger + " has " + cells.length + " cells");
        }
        for (int state = 0; state < cells.length; state++) {
            GRID[state][trigger.ordinal()] = cells[state];
        }
    }

    public static Decision decide(PaymentStatus state, PaymentTrigger trigger) {
        return GRID[state.ordinal()][trigger.ordinal()];
    }

    /** The status a single-target MOVE leads to. "P2|P8" (resolved by pay_by) is not single-target. */
    public static PaymentStatus target(String transitionId) {
        PaymentStatus target = TARGETS.get(transitionId);
        if (target == null) {
            throw new IllegalArgumentException("no single target for " + transitionId);
        }
        return target;
    }
}
