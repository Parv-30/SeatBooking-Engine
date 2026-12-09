package dev.seatflow.payment.domain;

/**
 * What a state machine says about one (state, trigger, context) triple.
 *
 * <p>{@code id} is the RFC 0002 transition (P1..P10, R1..R8) and is set only for MOVE; {@code effect} is the
 * side effect and is set only for FLAG and QUARANTINE. Every other combination is {@link Effect#NONE} with an
 * empty id. The caller performs what the decision says and nothing else.
 */
public record Decision(Action action, String id, Effect effect) {

    /** MOVE: transition {@code id}. STALE: ignore ("-"). IMPOSSIBLE: cannot happen ("!"), alert.
     *  REJECT: refuse (HTTP 409, wrong state). QUARANTINE: no state change, keep the message aside, with
     *  ALERT or VERIFY_P10. FLAG: no state change, perform {@code effect}. */
    public enum Action { MOVE, STALE, IMPOSSIBLE, REJECT, QUARANTINE, FLAG }

    /** The closed vocabulary of side effects. */
    public enum Effect {
        NONE,
        /** ask the provider (status query); the answer comes back as a trigger */
        QUERY,
        /** set escalated_at and alert */
        ESCALATE,
        /** set refund_on_settle */
        SET_REFUND_ON_SETTLE,
        /** set refund_on_settle, then query the provider to resolve the uncertainty */
        SET_REFUND_ON_SETTLE_AND_RESOLVE,
        /** create the refund (R1 of RFC 0002 5.3) under the payment lock */
        CREATE_REFUND_R1,
        /** alert only */
        ALERT,
        /** query the provider; if it confirms the wrong amount, apply P10 */
        VERIFY_P10
    }

    public Decision {
        if (action == null || id == null || effect == null) {
            throw new IllegalArgumentException("action, id and effect are required");
        }
        boolean hasEffect = action == Action.FLAG || action == Action.QUARANTINE;
        if ((action == Action.MOVE) == id.isEmpty() || (!hasEffect && effect != Effect.NONE)
                || (hasEffect && effect == Effect.NONE)) {
            throw new IllegalArgumentException("inconsistent decision " + action + " " + id + " " + effect);
        }
        if (action == Action.QUARANTINE && effect != Effect.ALERT && effect != Effect.VERIFY_P10) {
            throw new IllegalArgumentException("a quarantine alerts or verifies: " + effect);
        }
    }

    static Decision move(String id) {
        return new Decision(Action.MOVE, id, Effect.NONE);
    }

    static Decision stale() {
        return new Decision(Action.STALE, "", Effect.NONE);
    }

    static Decision impossible() {
        return new Decision(Action.IMPOSSIBLE, "", Effect.NONE);
    }

    static Decision reject() {
        return new Decision(Action.REJECT, "", Effect.NONE);
    }

    static Decision quarantine(Effect effect) {
        return new Decision(Action.QUARANTINE, "", effect);
    }

    static Decision flag(Effect effect) {
        return new Decision(Action.FLAG, "", effect);
    }
}
