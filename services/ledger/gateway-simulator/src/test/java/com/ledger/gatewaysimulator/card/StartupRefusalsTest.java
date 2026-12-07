package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Settings that must stop the application rather than weaken it. */
class StartupRefusalsTest {

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void aBlankServiceKeyIsRefused(String key) {
        assertThatThrownBy(() -> new ConnectorGuardFilter(new ConnectorConfig(-1), key))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " , ", "pk_live_abc", "sk_test_abc", "pk_test_ok,pk_live_abc"})
    void onlyTestPublishableKeysAreAccepted(String keys) {
        assertThatThrownBy(() -> new TokenController(null, null, keys)).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "http://localhost:5173,*", "https://*.example.test"})
    void aCorsWildcardIsRefused(String origins) {
        assertThatThrownBy(() -> new CorsConfig(origins)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void ordinarySettingsAreAccepted() {
        assertThatCode(() -> {
            new ConnectorGuardFilter(new ConnectorConfig(-1), "key");
            new TokenController(null, null, "pk_test_a, pk_test_b");
            new CorsConfig("http://localhost:5173");
            new CorsConfig("");
        }).doesNotThrowAnyException();
    }
}
