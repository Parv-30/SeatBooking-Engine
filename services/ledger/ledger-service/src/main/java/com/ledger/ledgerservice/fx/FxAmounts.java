package com.ledger.ledgerservice.fx;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;

/**
 * Pure conversion of a source minor-unit amount to a destination minor-unit amount (M9).
 *
 * <p>The rate is quoted major-unit to major-unit (1 USD = 0.92 EUR), so the amount is first
 * moved into major units using the source currency's ISO 4217 minor-unit exponent, multiplied,
 * then moved back into the destination currency's minor units. JPY (0 digits) and KWD (3 digits)
 * therefore convert correctly. Rounding is {@link RoundingMode#HALF_EVEN} (banker's rounding),
 * and {@link BigDecimal#longValueExact()} turns a silent overflow into an error.
 */
final class FxAmounts {

    private FxAmounts() {
    }

    static long convertMinor(long sourceAmountMinor, String sourceCurrency, String destCurrency,
                             BigDecimal rate) {
        if (rate == null || rate.signum() <= 0) {
            throw new UnprocessableFxTransferException("FX rate must be positive, got: " + rate);
        }
        int sourceDigits = fractionDigits(sourceCurrency);
        int destDigits = fractionDigits(destCurrency);
        BigDecimal destMinor = BigDecimal.valueOf(sourceAmountMinor)
                .movePointLeft(sourceDigits)
                .multiply(rate)
                .movePointRight(destDigits)
                .setScale(0, RoundingMode.HALF_EVEN);
        long result;
        try {
            result = destMinor.longValueExact();
        } catch (ArithmeticException overflow) {
            throw new UnprocessableFxTransferException(
                    "Converted destination amount overflows: " + destMinor.toPlainString(), overflow);
        }
        if (result <= 0) {
            throw new UnprocessableFxTransferException(
                    "Converted destination amount rounds to " + result + " " + destCurrency
                            + " minor units; the transfer amount is too small");
        }
        return result;
    }

    private static int fractionDigits(String currencyCode) {
        Currency currency;
        try {
            currency = Currency.getInstance(currencyCode);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new UnprocessableFxTransferException("Unsupported currency: " + currencyCode, e);
        }
        int digits = currency.getDefaultFractionDigits();
        if (digits < 0) {
            // Pseudo-currencies (XAU, XXX, ...) have no minor unit and are not transferable.
            throw new UnprocessableFxTransferException("Unsupported currency: " + currencyCode);
        }
        return digits;
    }
}
