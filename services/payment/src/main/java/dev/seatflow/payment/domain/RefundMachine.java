package dev.seatflow.payment.domain;

import static dev.seatflow.payment.domain.Decision.flag;
import static dev.seatflow.payment.domain.Decision.impossible;
import static dev.seatflow.payment.domain.Decision.move;
import static dev.seatflow.payment.domain.Decision.quarantine;
import static dev.seatflow.payment.domain.Decision.reject;
import static dev.seatflow.payment.domain.Decision.stale;

import java.util.Map;

/** The refund grid of RFC 0002 section 5.3, as a pure function. Refund status changes only through it. */
public final class RefundMachine {

    private static final Decision[][] GRID = new Decision[RefundStatus.values().length][RefundTrigger.values().length];

    private static final Map<String, RefundStatus> TARGETS = Map.of(
            "R1", RefundStatus.REQUESTED, "R2", RefundStatus.PENDING, "R3", RefundStatus.PENDING,
            "R4", RefundStatus.UNKNOWN, "R5", RefundStatus.SETTLED, "R6", RefundStatus.FAILED_ESCALATED,
            "R7", RefundStatus.PENDING, "R8", RefundStatus.FAILED_ESCALATED);

    // State order of every row: REQUESTED, PENDING, UNKNOWN, SETTLED, FAILED_ESCALATED.
    static {
        row(RefundTrigger.WORKER_TICK, move("R2"), flag("query"), flag("query"), stale(), flag("query"));
        row(RefundTrigger.ANSWER_ACCEPTED, impossible(), stale(), move("R3"), stale(), stale());
        row(RefundTrigger.ANSWER_TRANSIENT, stale(), move("R4"), stale(), stale(), stale());
        row(RefundTrigger.POSTED_MATCHED, impossible(), move("R5"), move("R5"), stale(), move("R5"));
        row(RefundTrigger.MISMATCH, quarantine("alert"), quarantine("alert"), quarantine("alert"),
                quarantine("alert"), quarantine("alert"));
        row(RefundTrigger.FAILED_OR_PERMANENT, move("R6"), move("R6"), move("R6"), impossible(), stale());
        row(RefundTrigger.ADMIN_RETRY, reject(), reject(), reject(), reject(), move("R7"));
        row(RefundTrigger.DUPLICATE_REQUEST, stale(), stale(), stale(), stale(), stale());
    }

    private RefundMachine() {
    }

    private static void row(RefundTrigger trigger, Decision... cells) {
        if (cells.length != RefundStatus.values().length) {
            throw new IllegalStateException("row " + trigger + " has " + cells.length + " cells");
        }
        for (int state = 0; state < cells.length; state++) {
            GRID[state][trigger.ordinal()] = cells[state];
        }
    }

    public static Decision decide(RefundStatus state, RefundTrigger trigger) {
        return GRID[state.ordinal()][trigger.ordinal()];
    }

    public static RefundStatus target(String transitionId) {
        RefundStatus target = TARGETS.get(transitionId);
        if (target == null) {
            throw new IllegalArgumentException("no target for " + transitionId);
        }
        return target;
    }
}
