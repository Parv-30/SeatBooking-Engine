package dev.seatflow.booking.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.booking.policy.PolicySnapshot.Slab;
import dev.seatflow.platform.admin.ApiException;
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
    private final FakePayment payment = new FakePayment();
    private final PolicyCache cache = new PolicyCache(payment, clock, Duration.ofSeconds(60), Duration.ofHours(24));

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
        PolicyCache nothing = new PolicyCache(() -> null, clock, Duration.ofSeconds(60), Duration.ofHours(24));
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
}
