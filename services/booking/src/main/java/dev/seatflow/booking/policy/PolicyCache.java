package dev.seatflow.booking.policy;

import dev.seatflow.platform.admin.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The active refund policy, at most {@code freshFor} (60 s) old while Payment answers. When Payment is down the last
 * copy is served only while it is younger than {@code maxStale} (24 h, RFC 0002 D18); older, or never fetched, is
 * {@code 503 POLICY_UNAVAILABLE}. Slabs are never invented and no default is used. A refresh runs outside any
 * transaction; concurrent refreshes are bounded by the client's bulkhead, and one that is refused falls back to the
 * cached copy like any other failure.
 */
@Component
public class PolicyCache {

    private static final Logger LOG = LoggerFactory.getLogger(PolicyCache.class);

    private record Cached(PolicySnapshot value, Instant fetchedAt) {
        Duration age(Clock clock) {
            return Duration.between(fetchedAt, clock.instant());
        }
    }

    private final PolicySource source;
    private final Clock clock;
    private final Duration freshFor;
    private final Duration maxStale;
    private final AtomicReference<Cached> cached = new AtomicReference<>();

    public PolicyCache(PolicySource source, Clock clock,
            @Value("${booking.policy.fresh-for:60s}") Duration freshFor,
            @Value("${booking.policy.max-stale:24h}") Duration maxStale) {
        this.source = source;
        this.clock = clock;
        this.freshFor = freshFor;
        this.maxStale = maxStale;
    }

    public PolicySnapshot current() {
        Cached c = cached.get();
        if (c != null && c.age(clock).compareTo(freshFor) < 0) {
            return c.value();
        }
        try {
            return refresh();
        } catch (Exception down) {
            if (c != null && c.age(clock).compareTo(maxStale) < 0) {
                LOG.atWarn().addKeyValue("ageSeconds", c.age(clock).toSeconds())
                        .addKeyValue("exceptionType", down.getClass().getName())
                        .log("refund policy refresh failed, serving the cached copy");
                return c.value();
            }
            LOG.atError().addKeyValue("exceptionType", down.getClass().getName())
                    .log("refund policy unavailable and no usable cached copy");
            throw new ApiException(503, "POLICY_UNAVAILABLE");
        }
    }

    private PolicySnapshot refresh() {
        PolicySnapshot fresh = source.activePolicy();
        if (fresh == null) {
            throw new IllegalStateException("policy source answered nothing");
        }
        cached.set(new Cached(fresh, clock.instant()));
        return fresh;
    }
}
