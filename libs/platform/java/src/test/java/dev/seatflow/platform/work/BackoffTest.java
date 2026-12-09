package dev.seatflow.platform.work;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class BackoffTest {

    @Test
    void checkoutDelaysFollowTheJitterBand() {
        assertThat(Backoff.CHECKOUT.delay(0, 0.0)).isEqualTo(Duration.ofMillis(375));
        assertThat(Backoff.CHECKOUT.delay(0, 1.0)).isEqualTo(Duration.ofMillis(625));
        assertThat(Backoff.CHECKOUT.delay(0, 0.5)).isEqualTo(Duration.ofMillis(500));
        assertThat(Backoff.CHECKOUT.delay(3, 0.5)).isEqualTo(Duration.ofSeconds(4));
        assertThat(Backoff.CHECKOUT.delay(10, 0.5)).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void slowCapsAtFiveMinutes() {
        assertThat(Backoff.SLOW.delay(20, 0.5)).isEqualTo(Duration.ofMinutes(5));
        assertThat(Backoff.SLOW.delay(20, 0.0)).isEqualTo(Duration.ofSeconds(225));
    }

    @Test
    void aHugeAttemptNumberDoesNotOverflow() {
        assertThat(Backoff.CHECKOUT.delay(Integer.MAX_VALUE, 0.5)).isEqualTo(Duration.ofSeconds(30));
        assertThat(Backoff.CHECKOUT.delay(64, 1.0)).isEqualTo(Duration.ofMillis(37_500));
    }

    @Test
    void rejectsNaNAndBadConfiguration() {
        assertThatThrownBy(() -> Backoff.CHECKOUT.delay(1, Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(Duration.ZERO, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(Duration.ofSeconds(2), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(null, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOutOfRangeInput() {
        assertThatThrownBy(() -> Backoff.CHECKOUT.delay(-1, 0.5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Backoff.CHECKOUT.delay(1, 1.5)).isInstanceOf(IllegalArgumentException.class);
    }
}
