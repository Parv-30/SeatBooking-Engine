package dev.seatflow.platform.work;

import java.time.Duration;

/** Exponential back-off with +-25% jitter, for retry times persisted in {@code next_retry_at}. */
public record Backoff(Duration base, Duration cap) {

    public Backoff {
        if (base == null || cap == null || base.isNegative() || base.isZero() || cap.compareTo(base) < 0
                || base.toMillis() > (1L << 31)) {
            throw new IllegalArgumentException("backoff: base must be positive (<= 2^31 ms) and cap >= base");
        }
    }

    public static final Backoff CHECKOUT = new Backoff(Duration.ofMillis(500), Duration.ofSeconds(30));
    public static final Backoff SLOW = new Backoff(Duration.ofMillis(500), Duration.ofMinutes(5));

    /**
     * @param attempt zero for the first retry
     * @param random01 a value in [0, 1], passed in so the jitter is testable
     * @implNote jitter is applied after the cap, so the longest delay is 1.25 x cap
     */
    public Duration delay(int attempt, double random01) {
        if (attempt < 0 || !(random01 >= 0 && random01 <= 1)) {
            throw new IllegalArgumentException("attempt must be >= 0 and random01 within [0, 1]");
        }
        long ms = Math.min(cap.toMillis(), base.toMillis() << Math.min(attempt, 30));
        return Duration.ofMillis((long) (ms * (0.75 + 0.5 * random01)));
    }
}
