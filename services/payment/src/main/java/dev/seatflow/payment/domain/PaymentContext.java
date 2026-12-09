package dev.seatflow.payment.domain;

/**
 * The facts the RFC 0002 5.2 guards need, read by the caller under the payment lock.
 *
 * @param mismatched     the row has {@code escalation_reason = MISMATCH} (P10): every trigger is ignored
 * @param payByPassed    {@code now >= pay_by}
 * @param bookingFlagged a {@code booking_flag} exists for the booking
 * @param leaseExpired   the worker lease on a CAPTURE_PENDING row has expired
 * @param graceElapsed   the 5 s grace after CAPTURED has passed
 */
public record PaymentContext(boolean mismatched, boolean payByPassed, boolean bookingFlagged,
                             boolean leaseExpired, boolean graceElapsed) {

    /** Nothing special: not mismatched, in time, not flagged, lease and grace not elapsed. */
    public static final PaymentContext NORMAL = new PaymentContext(false, false, false, false, false);
}
