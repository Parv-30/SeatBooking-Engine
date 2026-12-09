package dev.seatflow.payment.domain;

import static dev.seatflow.payment.domain.Decision.flag;
import static dev.seatflow.payment.domain.Decision.impossible;
import static dev.seatflow.payment.domain.Decision.move;
import static dev.seatflow.payment.domain.Decision.quarantine;
import dev.seatflow.payment.domain.Decision.Effect;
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
        row(RefundTrigger.ANSWER_ACCEPTED, impossible(), stale(), move("R3"), stale(), stale());
        row(RefundTrigger.ANSWER_TRANSIENT, stale(), move("R4"), stale(), stale(), stale());
        row(RefundTrigger.POSTED_MATCHED, impossible(), move("R5"), move("R5"), stale(), move("R5"));
        row(RefundTrigger.MISMATCH, quarantine(Effect.ALERT), quarantine(Effect.ALERT), quarantine(Effect.ALERT),
                quarantine(Effect.ALERT), quarantine(Effect.ALERT));
        row(RefundTrigger.FAILED_OR_PERMANENT, move("R6"), move("R6"), move("R6"), impossible(), stale());
        row(RefundTrigger.ADMIN_RETRY, reject(), reject(), reject(), reject(), move("R7"));
        row(RefundTrigger.DUPLICATE_REQUEST, stale(), stale(), stale(), stale(), stale());
    }

    private RefundMachine() {
    }

    private static void row(RefundTrigger trigger, Decision... cells) {
        if (trigger == RefundTrigger.WORKER_TICK) {
            throw new IllegalStateException("the tick is context-dependent");
        }
        if (cells.length != RefundStatus.values().length) {
            throw new IllegalStateException("row " + trigger + " has " + cells.length + " cells");
        }
        for (int state = 0; state < cells.length; state++) {
            GRID[state][trigger.ordinal()] = cells[state];
        }
    }

    /** The worker tick is resolved here: REQUESTED sends (R2), PENDING queries once the grace has passed,
     *  UNKNOWN and FAILED_ESCALATED query (a 404 for UNKNOWN is the caller's R2 resend, fed back by it). */
    public static Decision decide(RefundStatus state, RefundTrigger trigger, RefundContext ctx) {
        if (trigger == RefundTrigger.WORKER_TICK) {
            return switch (state) {
                case REQUESTED -> move("R2");
                case PENDING -> ctx.graceElapsed() ? flag(Effect.QUERY) : stale();
                case UNKNOWN, FAILED_ESCALATED -> flag(Effect.QUERY);
                case SETTLED -> stale();
            };
        }
        return GRID[state.ordinal()][trigger.ordinal()];
    }

    /**
     * The provider has no refund for the reference of an UNKNOWN one, so the earlier send never landed: resend with
     * the same key (R2, RFC 0002 5.3 "query; 404: R2"). Any other state does not resend.
     */
    public static Decision resend(RefundStatus state) {
        return state == RefundStatus.UNKNOWN ? move("R2") : stale();
    }

    /** The creation transitions: R1 (accepted) or R8 (rejected at creation, RFC 0002 5.3). There is no earlier state. */
    public static Decision created(boolean rejected) {
        return move(rejected ? "R8" : "R1");
    }

    public static RefundStatus target(String transitionId) {
        RefundStatus target = TARGETS.get(transitionId);
        if (target == null) {
            throw new IllegalArgumentException("no target for " + transitionId);
        }
        return target;
    }
}
