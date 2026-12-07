package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScenarioResolverTest {

    private static ScenarioResolver resolver(boolean headerEnabled, String capture) {
        return new ScenarioResolver(headerEnabled, 10000, "", capture, "", "");
    }

    @Test
    void headerThenCardThenSetting() {
        ScenarioResolver resolver = resolver(true, "DECLINE");

        assertThat(resolver.resolve("SUCCESS", "capture:TIMEOUT_APPLIED", "capture").scenario())
                .isEqualTo(Scenario.SUCCESS);
        assertThat(resolver.resolve(null, "capture:TIMEOUT_APPLIED", "capture").scenario())
                .isEqualTo(Scenario.TIMEOUT_APPLIED);
        assertThat(resolver.resolve(null, "void:ERROR_500_NOT_APPLIED", "capture").scenario())
                .isEqualTo(Scenario.DECLINE);
        assertThat(resolver.resolve(null, null, "authorize").scenario()).isEqualTo(Scenario.SUCCESS);
    }

    @Test
    void aVoidRefundIsARefundToTheCardNetwork() {
        assertThat(resolver(false, "").resolve(null, "refund:DECLINE", "void-refund").scenario())
                .isEqualTo(Scenario.DECLINE);
    }

    @Test
    void slowCarriesItsDelay() {
        ScenarioResolver.Injection injection = resolver(false, "SLOW:250").resolve("DECLINE", null, "capture");

        assertThat(injection.scenario()).isEqualTo(Scenario.SLOW);
        assertThat(injection.delayMs()).isEqualTo(250);
    }

    /** A typo in a setting must not silently mean success. */
    @Test
    void aBadSettingStopsTheStart() {
        assertThatThrownBy(() -> resolver(false, "TIMEOUT")).isInstanceOf(IllegalArgumentException.class);
    }
}
