package com.ledger.gatewaysimulator.card;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory token bucket per client address. The simulator runs as a single replica. */
@Component
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class TokenRateLimiter {

    private static final int MAX_BUCKETS = 10_000;

    private record Bucket(double tokens, long refilledAt, boolean allowed) {
    }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final double burst;
    private final double perNano;

    TokenRateLimiter(@Value("${sim.tokenize.per-minute:30}") int perMinute,
                     @Value("${sim.tokenize.burst:10}") int burst) {
        this.burst = burst;
        this.perNano = perMinute / 60e9;
    }

    boolean tryAcquire(String client) {
        long now = System.nanoTime();
        if (buckets.size() >= MAX_BUCKETS) {
            // A bucket that has refilled completely is the same as no bucket.
            buckets.values().removeIf(b -> b.tokens() + (now - b.refilledAt()) * perNano >= burst);
        }
        return buckets.compute(client, (key, old) -> {
            double tokens = old == null ? burst
                    : Math.min(burst, old.tokens() + Math.max(0, now - old.refilledAt()) * perNano);
            return tokens >= 1 ? new Bucket(tokens - 1, now, true) : new Bucket(tokens, now, false);
        }).allowed();
    }

    void reset() {
        buckets.clear();
    }
}
