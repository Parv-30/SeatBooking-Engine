package com.ledger.gatewaysimulator.api.dto;

/**
 * {@code outcome} is kept as a raw string and parsed strictly by the controller into
 * {@link com.ledger.gatewaysimulator.domain.WithdrawalOutcome}, so an unknown value is a 400 rather
 * than a Jackson enum-coercion error.
 */
public record ConfirmWithdrawalRequest(String outcome) {
}
