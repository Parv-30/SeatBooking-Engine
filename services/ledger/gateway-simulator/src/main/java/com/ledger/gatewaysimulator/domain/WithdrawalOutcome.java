package com.ledger.gatewaysimulator.domain;

import java.util.Optional;

/** The outcome a payment rail reports for a submitted withdrawal (C7). */
public enum WithdrawalOutcome {
    CONFIRMED, FAILED;

    /** Strict parse: exact enum name only; anything else (null, "confirmed", "") is empty. */
    public static Optional<WithdrawalOutcome> parse(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (WithdrawalOutcome outcome : values()) {
            if (outcome.name().equals(raw)) {
                return Optional.of(outcome);
            }
        }
        return Optional.empty();
    }
}
