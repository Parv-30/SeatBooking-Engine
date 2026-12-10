package dev.seatflow.booking.cancel;

import dev.seatflow.booking.policy.PolicySnapshot;
import dev.seatflow.booking.policy.PolicySnapshot.Slab;
import java.time.Duration;
import java.time.Instant;

/**
 * The refund slabs (RFC 0002 7.1, D1) as a pure function of the booking's own policy snapshot. The slabs are data,
 * ordered by {@code minSeconds} descending; the first one the time before the show reaches applies (at it only when
 * {@code inclusive}). {@code refund = floor(amountPaise * percent / 100)}, the rest is the fee. A show that has started
 * reaches no slab.
 */
public final class RefundCalculator {

    private RefundCalculator() {
    }

    public static Quote quote(PolicySnapshot p, long amountPaise, Instant showStartsAt, Instant at) {
        if (amountPaise < 0) {
            throw new IllegalArgumentException("amount must not be negative");
        }
        Duration before = Duration.between(at, showStartsAt);
        for (Slab slab : p.slabs()) {
            int compared = before.compareTo(Duration.ofSeconds(slab.minSeconds()));
            if (compared > 0 || (compared == 0 && slab.inclusive())) {
                long refund = Math.multiplyExact(amountPaise, (long) slab.percent()) / 100;
                String reason = refund > 0 ? null : slab.percent() == 0 ? "TOO_LATE" : "NOTHING_TO_REFUND";
                return new Quote(slab.percent(), refund, amountPaise - refund, refund > 0, reason);
            }
        }
        return new Quote(0, 0, amountPaise, false, "TOO_LATE");
    }
}
