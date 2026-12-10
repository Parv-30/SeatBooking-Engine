package dev.seatflow.booking.cancel;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.policy.PolicySnapshot;
import dev.seatflow.booking.policy.PolicySnapshot.Slab;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** RFC 0002 7.1 and project-rules.md section 4: every slab boundary to the millisecond, tiny and huge amounts. */
class RefundCalculatorTest {

    private static final Instant START = Instant.parse("2027-01-10T12:00:00Z");
    private static final Duration MS = Duration.ofMillis(1);
    private static final PolicySnapshot POLICY = new PolicySnapshot(UUID.randomUUID(), 1, List.of(
            new Slab(172800, false, 90), new Slab(43200, true, 75), new Slab(14400, true, 50), new Slab(0, true, 0)));
    private static final Quote TOO_LATE = new Quote(0, 0, 45000, false, "TOO_LATE");

    private static Quote quote(long amount, Duration beforeShow) {
        return RefundCalculator.quote(POLICY, amount, START, START.minus(beforeShow));
    }

    private static Quote paid(int percent, long refund) {
        return new Quote(percent, refund, 45000 - refund, true, null);
    }

    @Test
    void the48HourBoundary() {
        assertThat(quote(45000, Duration.ofHours(48).plus(MS))).isEqualTo(paid(90, 40500));
        assertThat(quote(45000, Duration.ofHours(48))).isEqualTo(paid(75, 33750));
        assertThat(quote(45000, Duration.ofHours(48).minus(MS))).isEqualTo(paid(75, 33750));
    }

    @Test
    void the12HourBoundary() {
        assertThat(quote(45000, Duration.ofHours(12).plus(MS))).isEqualTo(paid(75, 33750));
        assertThat(quote(45000, Duration.ofHours(12))).isEqualTo(paid(75, 33750));
        assertThat(quote(45000, Duration.ofHours(12).minus(MS))).isEqualTo(paid(50, 22500));
    }

    @Test
    void the4HourBoundaryAndAStartedShow() {
        assertThat(quote(45000, Duration.ofHours(4).plus(MS))).isEqualTo(paid(50, 22500));
        assertThat(quote(45000, Duration.ofHours(4))).isEqualTo(paid(50, 22500));
        assertThat(quote(45000, Duration.ofHours(4).minus(MS))).isEqualTo(TOO_LATE);
        assertThat(quote(45000, Duration.ZERO)).isEqualTo(TOO_LATE);
        assertThat(quote(45000, MS.negated())).isEqualTo(TOO_LATE);
        assertThat(quote(45000, Duration.ofHours(-1))).isEqualTo(TOO_LATE);
    }

    @Test
    void theRefundIsRoundedDownAndTheRemainderIsTheFee() {
        assertThat(quote(10001, Duration.ofHours(6))).isEqualTo(new Quote(50, 5000, 5001, true, null));
        assertThat(quote(99, Duration.ofHours(72))).isEqualTo(new Quote(90, 89, 10, true, null));
    }

    @Test
    void aRefundThatRoundsToNothingIsNotCancellable() {
        assertThat(quote(1, Duration.ofHours(24))).isEqualTo(new Quote(75, 0, 1, false, "NOTHING_TO_REFUND"));
    }

    @Test
    void theLargestAmountDoesNotOverflow() {
        long amount = Long.MAX_VALUE / 100;
        Quote q = quote(amount, Duration.ofHours(72));
        assertThat(q.refundPaise()).isEqualTo(amount * 90 / 100).isPositive();
        assertThat(q.refundPaise() + q.feePaise()).isEqualTo(amount);
    }

    @Test
    void theSlabsAreDataNotConstants() {
        PolicySnapshot other = new PolicySnapshot(UUID.randomUUID(), 2, List.of(new Slab(3600, true, 100)));
        assertThat(RefundCalculator.quote(other, 500, START, START.minusSeconds(3600)))
                .isEqualTo(new Quote(100, 500, 0, true, null));
        assertThat(RefundCalculator.quote(other, 500, START, START.minusSeconds(3599)))
                .isEqualTo(new Quote(0, 0, 500, false, "TOO_LATE"));
    }
}
