package com.ledger.gatewaysimulator.card;

import java.util.Map;

/**
 * What the simulator derives from a card number while it still has it. The number is discarded
 * after tokenization, so the test card's failure scenario ({@code operation:SCENARIO}) is stored
 * with the token. The numbers are listed in the module README.
 */
final class TestCards {

    private static final Map<String, String> SCENARIOS = Map.of(
            "4000000000000002", "authorize:DECLINE",
            "4000000000009995", "authorize:INSUFFICIENT_FUNDS",
            "4000000000000119", "capture:TIMEOUT_APPLIED",
            "4000000000000127", "capture:TIMEOUT_NOT_APPLIED",
            "4000000000000259", "void:ERROR_500_NOT_APPLIED",
            "4000000000000267", "refund:DECLINE",
            "4000000000000341", "capture:UNKNOWN_THEN_SUCCESS");

    private TestCards() {
    }

    /** Null for a card that succeeds. */
    static String scenario(String number) {
        return SCENARIOS.get(number);
    }

    static String brand(String number) {
        int two = Integer.parseInt(number.substring(0, 2));
        int four = Integer.parseInt(number.substring(0, 4));
        if (number.startsWith("4")) {
            return "VISA";
        }
        if ((two >= 51 && two <= 55) || (four >= 2221 && four <= 2720)) {
            return "MASTERCARD";
        }
        if (two == 34 || two == 37) {
            return "AMEX";
        }
        if (two == 60 || two == 65 || two == 81 || two == 82) {
            return "RUPAY";
        }
        return "UNKNOWN";
    }
}
