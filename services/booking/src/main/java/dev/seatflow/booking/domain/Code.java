package dev.seatflow.booking.domain;

/**
 * The answer of one grid cell. {@code transition} is the B-number of RFC 0002 section 5.1 for {@link Kind#MOVE}
 * and 0 for every other kind.
 */
public record Code(Kind kind, int transition) {

    /** Cell notation: MOVE is "Bn", STALE "-", IMPOSSIBLE "!", CONFLICT "409", REPLAY "replay", MIRROR "m", FLAG "flag". */
    public enum Kind { MOVE, STALE, IMPOSSIBLE, CONFLICT, REPLAY, MIRROR, FLAG }

    public Code {
        if (kind == null) {
            throw new IllegalArgumentException("kind");
        }
        if ((kind == Kind.MOVE) != (transition > 0)) {
            throw new IllegalArgumentException(kind + " with transition " + transition);
        }
    }

    public static Code move(int transition) {
        return new Code(Kind.MOVE, transition);
    }

    public static Code of(Kind kind) {
        return new Code(kind, 0);
    }

    public boolean isMove() {
        return kind == Kind.MOVE;
    }
}
