package com.ledger.ledgerservice.fx;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Plain unit test (no Spring, no Docker) for the M9 / H3 destination-amount math. */
class FxAmountsTest {

    @Test
    void convertsBetweenTwoDecimalCurrencies() {
        assertThat(FxAmounts.convertMinor(10_000L, "USD", "EUR", new BigDecimal("0.92"))).isEqualTo(9_200L);
    }

    @Test
    void respectsMinorUnitExponents() {
        // $100.00 at 150 JPY/USD is 15,000 yen, not 1,500,000.
        assertThat(FxAmounts.convertMinor(10_000L, "USD", "JPY", new BigDecimal("150"))).isEqualTo(15_000L);
        // 15,000 yen at 0.0066 USD/JPY is $99.00 = 9,900 cents.
        assertThat(FxAmounts.convertMinor(15_000L, "JPY", "USD", new BigDecimal("0.0066"))).isEqualTo(9_900L);
        // KWD has three minor digits.
        assertThat(FxAmounts.convertMinor(100L, "USD", "KWD", new BigDecimal("0.3075"))).isEqualTo(308L);
    }

    @Test
    void roundsHalfEven() {
        // 0.5 minor units -> 0 would be rejected, so use 2.5 -> 2 and 3.5 -> 4.
        assertThat(FxAmounts.convertMinor(5L, "USD", "EUR", new BigDecimal("0.5"))).isEqualTo(2L);
        assertThat(FxAmounts.convertMinor(7L, "USD", "EUR", new BigDecimal("0.5"))).isEqualTo(4L);
    }

    @Test
    void rejectsAmountsThatRoundToZero() {
        assertThatThrownBy(() -> FxAmounts.convertMinor(1L, "USD", "EUR", new BigDecimal("0.4")))
                .isInstanceOf(UnprocessableFxTransferException.class);
    }

    @Test
    void rejectsOverflowInsteadOfWrappingSilently() {
        assertThatThrownBy(() -> FxAmounts.convertMinor(Long.MAX_VALUE, "USD", "EUR", new BigDecimal("2")))
                .isInstanceOf(UnprocessableFxTransferException.class);
    }

    @Test
    void rejectsUnknownCurrenciesAndNonPositiveRates() {
        assertThatThrownBy(() -> FxAmounts.convertMinor(100L, "USD", "ZZZ", new BigDecimal("1")))
                .isInstanceOf(UnprocessableFxTransferException.class);
        assertThatThrownBy(() -> FxAmounts.convertMinor(100L, "USD", "EUR", BigDecimal.ZERO))
                .isInstanceOf(UnprocessableFxTransferException.class);
    }
}
