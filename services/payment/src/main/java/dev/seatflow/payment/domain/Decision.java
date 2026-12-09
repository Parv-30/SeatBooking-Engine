package dev.seatflow.payment.domain;

/**
 * What a state machine says about one (state, trigger) pair. {@code id} names the RFC 0002 transition
 * (P1..P10, R1..R8), a side effect, or a rejection code; the caller performs it.
 */
public record Decision(Action action, String id) {

    /** MOVE: transition {@code id}. STALE: ignore ("-"). IMPOSSIBLE: cannot happen ("!"), alert.
     *  REJECT: refuse with HTTP 409. QUARANTINE: no state change, keep the message aside, per {@code id}.
     *  FLAG: no state change, perform the side effect named by {@code id}. */
    public enum Action { MOVE, STALE, IMPOSSIBLE, REJECT, QUARANTINE, FLAG }

    public Decision {
        if (action == null || id == null) {
            throw new IllegalArgumentException("action and id are required");
        }
    }

    static Decision move(String id) {
        return new Decision(Action.MOVE, id);
    }

    static Decision stale() {
        return new Decision(Action.STALE, "");
    }

    static Decision impossible() {
        return new Decision(Action.IMPOSSIBLE, "");
    }

    static Decision reject() {
        return new Decision(Action.REJECT, "409");
    }

    static Decision quarantine(String id) {
        return new Decision(Action.QUARANTINE, id);
    }

    static Decision flag(String id) {
        return new Decision(Action.FLAG, id);
    }
}
