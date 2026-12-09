package dev.seatflow.booking.domain;

import java.util.Objects;

/**
 * The answer of one grid cell. {@code transition} is the B-number of RFC 0002 section 5.1 for {@link Kind#MOVE}
 * and 0 for every other kind. A MOVE can only be made by {@link BookingMachine#decide} (the factory is
 * package-private), so a caller cannot fabricate a transition; {@code BookingStore.move} re-decides as well.
 */
public final class Code {

    /** Cell notation: MOVE is "Bn", STALE "-", IMPOSSIBLE "!", CONFLICT "409", REPLAY "replay", MIRROR "m", FLAG "flag". */
    public enum Kind { MOVE, STALE, IMPOSSIBLE, CONFLICT, REPLAY, MIRROR, FLAG }

    private final Kind kind;
    private final int transition;

    private Code(Kind kind, int transition) {
        if (kind == null) {
            throw new IllegalArgumentException("kind");
        }
        if ((kind == Kind.MOVE) != (transition > 0)) {
            throw new IllegalArgumentException(kind + " with transition " + transition);
        }
        this.kind = kind;
        this.transition = transition;
    }

    /** Package-private on purpose: only the machine (and its own tests) makes a MOVE. */
    static Code move(int transition) {
        return new Code(Kind.MOVE, transition);
    }

    static Code of(Kind kind) {
        return new Code(kind, 0);
    }

    public Kind kind() {
        return kind;
    }

    public int transition() {
        return transition;
    }

    public boolean isMove() {
        return kind == Kind.MOVE;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Code c && c.kind == kind && c.transition == transition;
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, transition);
    }

    @Override
    public String toString() {
        return isMove() ? "B" + transition : kind.name();
    }
}
