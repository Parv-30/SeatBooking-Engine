package dev.seatflow.booking.policy;

import dev.seatflow.platform.admin.ApiException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The active refund policy, at most {@code freshFor} (60 s) old while Payment answers. When Payment is down the last
 * copy is served only while it is younger than {@code maxStale} (default 24 h, RFC 0002 D18; configurable but never
 * above 24 h, checked at start); older, or never fetched, is {@code 503 POLICY_UNAVAILABLE}. Slabs are never invented
 * and no default is used.
 *
 * <p>Refreshes are single-flight: a burst of callers after the copy expires makes one Payment call, the others wait for
 * it and take its result. If that call failed, the waiters go straight to the fallback instead of each trying again.
 * Every response served from a copy that could not be refreshed counts in {@code booking_policy_cache_fallback_total},
 * and the first one in each 5 minutes logs at WARN with {@code alert=true} and counts in
 * {@code booking_policy_stale_alert_total}.
 */
@Component
public class PolicyCache {

    public static final Duration CEILING = Duration.ofHours(24);
    static final Duration ALERT_EVERY = Duration.ofMinutes(5);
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
    private final Counter fallbacks;
    private final Counter alerts;
    private final AtomicReference<Cached> cached = new AtomicReference<>();
    private final ReentrantLock refreshing = new ReentrantLock();
    private volatile long failures;
    private Instant lastAlert;

    public PolicyCache(PolicySource source, Clock clock, MeterRegistry meters,
            @Value("${booking.policy.fresh-for:60s}") Duration freshFor,
            @Value("${booking.policy.max-stale:PT24H}") Duration maxStale) {
        if (freshFor == null || freshFor.isNegative() || freshFor.isZero()) {
            throw new IllegalArgumentException("booking.policy.fresh-for must be positive");
        }
        if (maxStale == null || maxStale.isNegative() || maxStale.isZero() || maxStale.compareTo(CEILING) > 0) {
            throw new IllegalArgumentException("booking.policy.max-stale must be positive and at most 24h (RFC 0002 D18)");
        }
        this.source = source;
        this.clock = clock;
        this.freshFor = freshFor;
        this.maxStale = maxStale;
        this.fallbacks = meters.counter("booking_policy_cache_fallback_total");
        this.alerts = meters.counter("booking_policy_stale_alert_total");
    }

    public PolicySnapshot current() {
        Cached c = cached.get();
        if (fresh(c)) {
            return c.value();
        }
        long failuresSeen = failures;
        refreshing.lock();
        try {
            Cached again = cached.get();
            if (fresh(again)) {
                return again.value();             // another caller refreshed while this one waited
            }
            if (failures != failuresSeen) {
                return fallback(again, null);     // it failed while this one waited: do not call Payment again
            }
            try {
                return refresh();
            } catch (Exception down) {
                failures++;
                return fallback(again, down);
            }
        } finally {
            refreshing.unlock();
        }
    }

    private boolean fresh(Cached c) {
        return c != null && c.age(clock).compareTo(freshFor) < 0;
    }

    private PolicySnapshot fallback(Cached c, Exception down) {
        if (c != null && c.age(clock).compareTo(maxStale) < 0) {
            fallbacks.increment();
            Instant now = clock.instant();
            boolean alert;
            synchronized (alerts) {
                alert = lastAlert == null || Duration.between(lastAlert, now).compareTo(ALERT_EVERY) >= 0;
                if (alert) {
                    lastAlert = now;
                }
            }
            if (alert) {
                alerts.increment();
                LOG.atWarn().addKeyValue("alert", true).addKeyValue("ageSeconds", c.age(clock).toSeconds())
                        .addKeyValue("exceptionType", down == null ? "none" : down.getClass().getName())
                        .log("refund policy refresh failed, serving the cached copy");
            }
            return c.value();
        }
        LOG.atError().addKeyValue("alert", true)
                .addKeyValue("exceptionType", down == null ? "none" : down.getClass().getName())
                .log("refund policy unavailable and no usable cached copy");
        throw new ApiException(503, "POLICY_UNAVAILABLE");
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
