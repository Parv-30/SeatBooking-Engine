package com.ledger.ledgerservice.webhook;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class WebhookBackoffTest {

    @Test
    void doublesFromOneSecondToFiveMinutes() {
        assertThat(WebhookDispatcher.retryDelaySeconds(1, 0)).isEqualTo(1.0);
        assertThat(WebhookDispatcher.retryDelaySeconds(2, 0)).isEqualTo(2.0);
        assertThat(WebhookDispatcher.retryDelaySeconds(9, 0)).isEqualTo(256.0);
        assertThat(WebhookDispatcher.retryDelaySeconds(10, 0)).isEqualTo(300.0);
        assertThat(WebhookDispatcher.retryDelaySeconds(1000, 0)).isEqualTo(300.0);
    }

    @Test
    void jitterTakesUpToAQuarterOffAndNeverPassesTheCap() {
        assertThat(WebhookDispatcher.retryDelaySeconds(1, 0.5)).isEqualTo(0.875);
        assertThat(WebhookDispatcher.retryDelaySeconds(1000, 1)).isEqualTo(225.0);
        assertThat(WebhookDispatcher.retryDelaySeconds(3, 0.999999)).isCloseTo(3.0, within(0.001));
    }
}
