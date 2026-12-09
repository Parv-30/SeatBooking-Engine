package dev.seatflow.payment.app;

import java.util.UUID;

/**
 * A request to refund a booking's payment.
 *
 * @param basis POLICY: {@code floor(amount * slabPercent / 100)} must equal {@code requestedPaise}; FULL: the whole
 *              unrefunded amount (compensation); MISMATCH: exactly the posted amount (P10)
 * @param requestedPaise what the caller asked for: audit only, never paid
 * @param slabPercent the slab, for POLICY
 */
public record RefundCommand(UUID bookingId, Basis basis, Long requestedPaise, Integer slabPercent, String trigger,
                            EventContext ctx) {

    public enum Basis { POLICY, FULL, MISMATCH }

    public static RefundCommand full(UUID bookingId, String trigger, EventContext ctx) {
        return new RefundCommand(bookingId, Basis.FULL, null, null, trigger, ctx);
    }
}
