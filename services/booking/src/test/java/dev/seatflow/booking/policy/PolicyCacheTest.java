package dev.seatflow.booking.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.booking.policy.PolicySnapshot.Slab;
import dev.seatflow.platform.admin.ApiException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The 60 s / 24 h rule of RFC 0002 6.2 and D18 with a fake clock and a fake Payment. */
class PolicyCacheTest {

    private static final class FakeClock extends Clock {
        Instant now = Instant.parse("2026-12-10T10:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    private static final class FakePayment implements PolicySource {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean down;
        volatile int version = 1;

        @Override
        public PolicySnapshot activePolicy() {
            calls.incrementAndGet();
            if (down) {
                throw new IllegalStateException("payment down");
            }
            return new PolicySnapshot(UUID.nameUUIDFromBytes(("v" + version).getBytes()), version,
                    List.of(new Slab(172800, false, 90), new Slab(0, true, 0)));
        }
    }

    private final FakeClock clock = new FakeClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final FakePayment payment = new FakePayment();
    private final PolicyCache cache = new PolicyCache(payment, clock, meters, Duration.ofSeconds(60), Duration.ofHours(24));

    @Test
    void ageFiftyNineSecondsDoesNotFetch() {
        cache.current();
        clock.advance(Duration.ofSeconds(59));
        payment.version = 2;
        assertThat(cache.current().version()).isEqualTo(1);
        assertThat(payment.calls).hasValue(1);
    }

    @Test
    void ageSixtyOneSecondsFetchesAgain() {
        cache.current();
        clock.advance(Duration.ofSeconds(61));
        payment.version = 2;
        assertThat(cache.current().version()).isEqualTo(2);
        assertThat(payment.calls).hasValue(2);
    }

    @Test
    void exactlySixtySecondsIsStaleAndFetches() {
        cache.current();
        clock.advance(Duration.ofSeconds(60));
        cache.current();
        assertThat(payment.calls).hasValue(2);
    }

    @Test
    void paymentDownAtTwentyThreeHoursFiftyNineReturnsTheCachedCopy() {
        PolicySnapshot first = cache.current();
        payment.down = true;
        clock.advance(Duration.ofHours(23).plusMinutes(59));
        assertThat(cache.current()).isEqualTo(first);
    }

    @Test
    void paymentDownAtTwentyFourHoursIs503() {
        cache.current();
        payment.down = true;
        clock.advance(Duration.ofHours(24));
        assertThatThrownBy(cache::current).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(503);
            assertThat(e.code()).isEqualTo("POLICY_UNAVAILABLE");
        });
    }

    @Test
    void neverFetchedAndPaymentDownIs503() {
        payment.down = true;
        assertThatThrownBy(cache::current).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(503);
            assertThat(e.code()).isEqualTo("POLICY_UNAVAILABLE");
        });
    }

    @Test
    void aFailedRefreshDoesNotRefreshTheAgeOfTheCachedCopy() {
        cache.current();
        payment.down = true;
        clock.advance(Duration.ofHours(12));
        cache.current();                                  // served stale
        clock.advance(Duration.ofHours(12));              // 24 h after the only successful fetch
        assertThatThrownBy(cache::current).isInstanceOf(ApiException.class);
    }

    @Test
    void recoveryAfterAnOutageServesTheNewPolicy() {
        cache.current();
        payment.down = true;
        clock.advance(Duration.ofMinutes(5));
        cache.current();
        payment.down = false;
        payment.version = 4;
        assertThat(cache.current().version()).isEqualTo(4);
    }

    @Test
    void aNullAnswerCountsAsDown() {
        PolicyCache nothing = new PolicyCache(() -> null, clock, meters, Duration.ofSeconds(60), Duration.ofHours(24));
        assertThatThrownBy(nothing::current).isInstanceOf(ApiException.class);
    }

    @Test
    void aSnapshotNeedsSlabsAndAVersion() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> new PolicySnapshot(id, 1, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySnapshot(id, 0, List.of(new Slab(0, true, 0))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Slab(0, true, 101)).isInstanceOf(IllegalArgumentException.class);
    }

    private double count(String name) {
        return meters.counter(name).count();
    }

    @Test
    void everyResponseFromACachedCopyIsCountedAndTheAlertFiresOncePerFiveMinutes() {
        cache.current();
        payment.down = true;
        clock.advance(Duration.ofMinutes(2));
        cache.current();
        cache.current();
        clock.advance(Duration.ofMinutes(2));
        cache.current();
        assertThat(count("booking_policy_cache_fallback_total")).isEqualTo(3);
        assertThat(count("booking_policy_stale_alert_total")).isEqualTo(1);
        clock.advance(Duration.ofMinutes(4));        // 6 min after the first alert
        cache.current();
        assertThat(count("booking_policy_cache_fallback_total")).isEqualTo(4);
        assertThat(count("booking_policy_stale_alert_total")).isEqualTo(2);
    }

    @Test
    void aHealthyPaymentCountsNoFallback() {
        cache.current();
        clock.advance(Duration.ofMinutes(5));
        cache.current();
        assertThat(count("booking_policy_cache_fallback_total")).isZero();
        assertThat(count("booking_policy_stale_alert_total")).isZero();
    }

    @Test
    void maxStaleIsValidatedAtStart() {
        for (Duration bad : new Duration[] {Duration.ZERO, Duration.ofHours(-1), Duration.ofHours(24).plusSeconds(1)}) {
            assertThatThrownBy(() -> new PolicyCache(payment, clock, meters, Duration.ofSeconds(60), bad))
                    .as(bad.toString()).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new PolicyCache(payment, clock, meters, Duration.ZERO, Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class);
        new PolicyCache(payment, clock, meters, Duration.ofSeconds(60), Duration.ofHours(24));   // the ceiling itself is fine
        new PolicyCache(payment, clock, meters, Duration.ofSeconds(60), Duration.ofHours(2));
    }

    @Test
    void aBurstAfterExpiryMakesOnePaymentCall() throws Exception {
        cache.current();
        clock.advance(Duration.ofSeconds(61));
        java.util.concurrent.CountDownLatch inCall = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        PolicyCache slow = new PolicyCache(() -> {
            calls.incrementAndGet();
            inCall.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new PolicySnapshot(UUID.randomUUID(), 2, List.of(new Slab(0, true, 0)));
        }, clock, meters, Duration.ofSeconds(60), Duration.ofHours(24));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        List<java.util.concurrent.Future<PolicySnapshot>> out = new java.util.ArrayList<>();
        out.add(pool.submit(slow::current));
        inCall.await();
        for (int i = 0; i < 9; i++) {
            out.add(pool.submit(slow::current));
        }
        Thread.sleep(200);
        release.countDown();
        java.util.Set<UUID> ids = new java.util.HashSet<>();
        for (var f : out) {
            ids.add(f.get().policyId());
        }
        pool.shutdown();
        assertThat(calls).hasValue(1);
        assertThat(ids).hasSize(1);
    }

    @Test
    void waitersOfAFailedRefreshDoNotEachCallPaymentAgain() throws Exception {
        java.util.concurrent.CountDownLatch inCall = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        PolicyCache failing = new PolicyCache(() -> {
            if (calls.incrementAndGet() == 1) {
                return new PolicySnapshot(UUID.randomUUID(), 1, List.of(new Slab(0, true, 0)));
            }
            inCall.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("down");
        }, clock, meters, Duration.ofSeconds(60), Duration.ofHours(24));
        PolicySnapshot first = failing.current();
        clock.advance(Duration.ofSeconds(61));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        List<java.util.concurrent.Future<PolicySnapshot>> out = new java.util.ArrayList<>();
        out.add(pool.submit(failing::current));
        while (calls.get() < 2) {
            Thread.sleep(10);
        }
        for (int i = 0; i < 9; i++) {
            out.add(pool.submit(failing::current));
        }
        Thread.sleep(200);
        release.countDown();
        for (var f : out) {
            assertThat(f.get()).isEqualTo(first);
        }
        pool.shutdown();
        assertThat(calls).as("one initial fetch and one failed refresh, not ten").hasValue(2);
        assertThat(count("booking_policy_cache_fallback_total")).isEqualTo(10);
    }

    @Test
    void slabOrderIsValidatedOnReceipt() {
        UUID id = UUID.randomUUID();
        for (List<Slab> bad : List.of(
                List.of(new Slab(0, true, 0), new Slab(10, true, 0)),                    // ascending minSeconds
                List.of(new Slab(100, true, 50), new Slab(100, true, 50)),                // equal minSeconds
                List.of(new Slab(100, true, 10), new Slab(50, true, 20)),                 // percent rises
                List.of(new Slab(100, true, 50), new Slab(0, true, 10)))) {               // pays when the show starts
            assertThatThrownBy(() -> new PolicySnapshot(id, 1, bad)).as(bad.toString())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        new PolicySnapshot(id, 1, List.of(new Slab(172800, false, 90), new Slab(43200, true, 75),
                new Slab(14400, true, 50), new Slab(0, true, 0)));
    }
}
