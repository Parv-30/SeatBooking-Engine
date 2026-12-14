package dev.seatflow.booking.domain;

import static dev.seatflow.booking.domain.BookingStatus.AWAITING_PAYMENT;
import static dev.seatflow.booking.domain.BookingStatus.CANCELLATION_PENDING;
import static dev.seatflow.booking.domain.BookingStatus.CANCELLED;
import static dev.seatflow.booking.domain.BookingStatus.COMPENSATING;
import static dev.seatflow.booking.domain.BookingStatus.CONFIRMED;
import static dev.seatflow.booking.domain.BookingStatus.CONFIRMING_SEATS;
import static dev.seatflow.booking.domain.BookingStatus.EXPIRED;
import static dev.seatflow.booking.domain.BookingStatus.FAILED_PAYMENT;
import static dev.seatflow.booking.domain.BookingStatus.FAILED_SEATS_UNAVAILABLE;
import static dev.seatflow.booking.domain.BookingStatus.PAYMENT_UNKNOWN;
import static dev.seatflow.booking.domain.BookingStatus.PENDING;
import static dev.seatflow.booking.domain.BookingStatus.REFUNDED;
import static dev.seatflow.booking.domain.BookingStatus.REFUND_PENDING;
import static dev.seatflow.booking.domain.BookingStatus.RESERVING_SEATS;

import dev.seatflow.booking.domain.Code.Kind;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The booking grid of RFC 0002 section 5.1 as a pure function. Booking status changes only through it, applied by
 * {@code BookingStore.move}. A transition is the B-number of the RFC; B1 (create) is an insert and has no cell.
 */
public final class BookingMachine {

    private record Transition(Set<BookingStatus> from, BookingStatus to) {
    }

    private static Transition t(BookingStatus to, BookingStatus... from) {
        return new Transition(EnumSet.copyOf(List.of(from)), to);
    }

    /** Source states and target of every transition id (the table above the grid in RFC 5.1). B5 keeps AP. */
    private static final Map<Integer, Transition> TRANSITIONS = Map.ofEntries(
            Map.entry(1, t(PENDING, PENDING)),
            Map.entry(2, t(RESERVING_SEATS, PENDING)),
            Map.entry(3, t(AWAITING_PAYMENT, RESERVING_SEATS)),
            Map.entry(4, t(FAILED_SEATS_UNAVAILABLE, RESERVING_SEATS)),
            Map.entry(5, t(AWAITING_PAYMENT, AWAITING_PAYMENT)),
            Map.entry(6, t(CONFIRMING_SEATS, AWAITING_PAYMENT, PAYMENT_UNKNOWN)),
            Map.entry(7, t(FAILED_PAYMENT, AWAITING_PAYMENT, PAYMENT_UNKNOWN)),
            Map.entry(8, t(PAYMENT_UNKNOWN, AWAITING_PAYMENT)),
            Map.entry(9, t(EXPIRED, AWAITING_PAYMENT)),
            Map.entry(12, t(COMPENSATING, AWAITING_PAYMENT, PAYMENT_UNKNOWN)),
            Map.entry(13, t(COMPENSATING, PAYMENT_UNKNOWN)),
            Map.entry(14, t(CONFIRMED, CONFIRMING_SEATS)),
            Map.entry(15, t(COMPENSATING, CONFIRMING_SEATS)),
            Map.entry(16, t(COMPENSATING, AWAITING_PAYMENT, PAYMENT_UNKNOWN, FAILED_SEATS_UNAVAILABLE, FAILED_PAYMENT,
                    EXPIRED)),
            Map.entry(17, t(CANCELLATION_PENDING, CONFIRMED)),
            Map.entry(19, t(CANCELLED, CANCELLATION_PENDING)),
            Map.entry(20, t(REFUND_PENDING, COMPENSATING, FAILED_SEATS_UNAVAILABLE, FAILED_PAYMENT, EXPIRED)),
            Map.entry(21, t(FAILED_PAYMENT, COMPENSATING)),
            Map.entry(22, t(REFUNDED, COMPENSATING, REFUND_PENDING, FAILED_SEATS_UNAVAILABLE, FAILED_PAYMENT, EXPIRED)));

    private static final Code S = Code.of(Kind.STALE);
    private static final Code X = Code.of(Kind.IMPOSSIBLE);
    private static final Code C = Code.of(Kind.CONFLICT);
    private static final Code R = Code.of(Kind.REPLAY);
    private static final Code M = Code.of(Kind.MIRROR);
    private static final Code F = Code.of(Kind.FLAG);

    private static final Code[][] GRID = new Code[BookingStatus.values().length][Trigger.values().length];

    private static Code b(int transition) {
        return Code.move(transition);
    }

    // State order of every row: PE RS AP PU CS CO FS FP CM RP RD CP CA EX.
    static {
        row(Trigger.RESERVE_START, b(2), S, S, S, S, S, S, S, S, S, S, S, S, S);
        row(Trigger.RESERVE_OK, X, b(3), S, S, S, S, S, S, S, S, S, S, S, S);
        row(Trigger.RESERVE_REJECTED, S, b(4), S, S, S, S, S, S, S, S, S, S, S, S);
        row(Trigger.PAY, C, C, b(5), S, S, S, C, C, C, C, C, C, C, C);
        row(Trigger.SETTLED_MATCH, X, X, b(6), b(6), S, S, b(16), b(16), S, S, S, S, S, b(16));
        row(Trigger.SETTLED_BAD, X, X, b(16), b(16), X, X, b(16), b(16), S, S, S, X, X, b(16));
        // CM: B21 only while payment_settled_at is null, decided in decide()
        row(Trigger.PAYMENT_FAILED, X, X, b(7), b(7), X, X, S, S, b(21), S, S, X, X, S);
        row(Trigger.OUTCOME_UNKNOWN, X, X, b(8), S, S, S, S, S, S, S, S, S, S, S);
        // AP: B8 only with a payment requested, decided in decide()
        row(Trigger.FLAG_LEAD, S, S, b(8), S, F, S, S, S, S, S, S, S, S, S);
        row(Trigger.UNKNOWN_DEADLINE, S, S, S, b(13), S, S, S, S, S, S, S, S, S, S);
        // AP: B9 only without a payment request, decided in decide()
        row(Trigger.UNPAID_EXPIRY, S, S, b(9), S, S, S, S, S, S, S, S, S, S, S);
        // AP: B9 without a payment request, B12 with one, decided in decide()
        row(Trigger.SEATS_EXPIRED, S, b(4), b(9), b(12), S, X, S, S, S, S, S, X, S, S);
        row(Trigger.CONFIRM_OK, X, X, X, X, b(14), S, X, X, S, S, S, S, S, X);
        row(Trigger.RESERVATION_LOST, S, S, S, S, b(15), S, S, S, S, S, S, S, S, S);
        row(Trigger.CUSTOMER_CANCEL, C, C, C, C, C, b(17), C, C, C, C, C, R, R, C);
        row(Trigger.RELEASED, S, S, S, S, S, S, S, S, S, S, S, b(19), S, S);
        row(Trigger.REFUND_CREATED, X, X, S, S, X, X, b(20), b(20), b(20), S, S, M, M, b(20));
        row(Trigger.REFUND_SETTLED, X, X, S, S, X, X, b(22), b(22), b(22), b(22), S, M, M, b(22));
        row(Trigger.REFUND_OTHER, X, X, S, S, X, X, M, M, M, M, S, M, M, M);
        // AP: B9 without a payment request, B12 with one, decided in decide(). CONFIRMING_SEATS is left to finish
        row(Trigger.SHOW_CANCELLED, S, S, b(9), b(12), S, b(17), S, S, S, S, S, S, S, S);
        for (Trigger trigger : Trigger.values()) {
            for (BookingStatus state : BookingStatus.values()) {
                Code cell = GRID[state.ordinal()][trigger.ordinal()];
                if (cell == null) {
                    throw new IllegalStateException("no cell for " + trigger + " in " + state);
                }
                if (cell.isMove() && !allowedFrom(cell.transition(), state)) {
                    throw new IllegalStateException("B" + cell.transition() + " is not a move out of " + state);
                }
            }
        }
    }

    private BookingMachine() {
    }

    private static void row(Trigger trigger, Code... cells) {
        if (cells.length != BookingStatus.values().length) {
            throw new IllegalStateException("row " + trigger + " has " + cells.length + " cells");
        }
        for (int state = 0; state < cells.length; state++) {
            GRID[state][trigger.ordinal()] = cells[state];
        }
    }

    /**
     * The cell for one state and trigger. Persisted-fact guards are decided here so no caller can lose them: in AP,
     * FLAG_LEAD is B8 only with a payment requested and UNPAID_EXPIRY is B9 only without one (else stale);
     * SEATS_EXPIRED and SHOW_CANCELLED in AP are B9 without a payment request and B12 with one; PAYMENT_FAILED in CM is B21 only while
     * no payment settled (otherwise stale: a late failure must not undo a settled payment).
     *
     * <p>Guards that need a clock or amounts stay with whoever raises the trigger, because this function has
     * neither: B3 (time left after reserve), the timing of B8 ({@code now >= reservedUntil - flag-lead}), B13
     * ({@code now >= unknownDeadline}), B5 ({@code now < pay_by}), and B6's amount, currency and booking match.
     *
     * <p>RFC 5.1: a PaymentSettled or PaymentMismatched whose cell is stale in CM, RP or RD still sets
     * {@code payment_settled_at} when it is null (so B21 stays closed). That is not a status move, so the caller
     * applies it with {@code BookingStore.markPaymentSettled} after a STALE answer.
     */
    public static Code decide(BookingStatus state, Trigger trigger, Facts facts) {
        if (state == null || trigger == null || facts == null) {
            throw new IllegalArgumentException("state, trigger and facts are required");
        }
        if (state == AWAITING_PAYMENT) {
            if (trigger == Trigger.SEATS_EXPIRED || trigger == Trigger.SHOW_CANCELLED) {
                return facts.paymentRequested() ? b(12) : b(9);
            }
            if (trigger == Trigger.UNPAID_EXPIRY) {
                return facts.paymentRequested() ? S : b(9);
            }
            if (trigger == Trigger.FLAG_LEAD) {
                return facts.paymentRequested() ? b(8) : S;
            }
        }
        if (trigger == Trigger.PAYMENT_FAILED && state == COMPENSATING) {
            return facts.paymentSettled() ? S : b(21);
        }
        return GRID[state.ordinal()][trigger.ordinal()];
    }

    /**
     * B1, the creation of a booking (RFC 0002 section 5.1): the only way to make the code {@code BookingStore.create}
     * accepts, so a booking cannot be inserted in any state but the one B1 leaves it in.
     */
    public static Code created() {
        return b(1);
    }

    /** The status a transition leaves the booking in. */
    public static BookingStatus target(int transition) {
        return transitionOf(transition).to();
    }

    /** Whether the transition may start in {@code state}. */
    public static boolean allowedFrom(int transition, BookingStatus state) {
        return transitionOf(transition).from().contains(state);
    }

    private static Transition transitionOf(int transition) {
        Transition found = TRANSITIONS.get(transition);
        if (found == null) {
            throw new IllegalArgumentException("unknown booking transition B" + transition);
        }
        return found;
    }
}
