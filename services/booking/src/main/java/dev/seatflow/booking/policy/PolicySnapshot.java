package dev.seatflow.booking.policy;

import java.util.List;
import java.util.UUID;

/**
 * The refund policy as Payment published it: a version and the full slab list. A booking stores the whole list, not
 * only the version (project-rules.md section 4), so a later policy change never touches a booking already made. Slabs are
 * data: this class checks their shape, it does not interpret them (the refund calculator, Task 36, does).
 */
public record PolicySnapshot(UUID policyId, int version, List<Slab> slabs) {

    static final int MAX_SLABS = 32;

    /** One slab: {@code percent} is refunded when the time before the show is at least {@code minSeconds} (above it unless {@code inclusive}). */
    public record Slab(long minSeconds, boolean inclusive, int percent) {

        public Slab {
            if (minSeconds < 0 || percent < 0 || percent > 100) {
                throw new IllegalArgumentException("slab out of range");
            }
        }
    }

    public PolicySnapshot {
        if (policyId == null || version < 1 || slabs == null || slabs.isEmpty() || slabs.size() > MAX_SLABS) {
            throw new IllegalArgumentException("refund policy needs an id, a version and 1.." + MAX_SLABS + " slabs");
        }
        slabs = List.copyOf(slabs);
    }
}
