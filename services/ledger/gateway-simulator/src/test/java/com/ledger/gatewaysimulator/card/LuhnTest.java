package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class LuhnTest {

    @Test
    void acceptsAValidNumberAndRejectsAWrongCheckDigit() {
        assertThat(Luhn.valid("4111111111111111")).isTrue();
        assertThat(Luhn.valid("4111111111111112")).isFalse();
    }

    @ParameterizedTest
    // 11 and 20 digits (both pass the checksum), then non-digits, blanks and non-ASCII digits.
    @ValueSource(strings = {"00000000000", "00000000000000000000", "", "4111 1111 1111 1111",
            "411111111111111a", "-111111111111111", "４１１１１１１１１１１１１１１１"})
    void rejectsWrongLengthsAndNonDigits(String number) {
        assertThat(Luhn.valid(number)).isFalse();
    }

    @Test
    void rejectsNull() {
        assertThat(Luhn.valid(null)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"4111111111111111", "4000000000000002", "4000000000009995", "4000000000000119",
            "4000000000000127", "4000000000000259", "4000000000000267", "4000000000000341"})
    void everyDocumentedTestCardPasses(String number) {
        assertThat(Luhn.valid(number)).isTrue();
    }
}
