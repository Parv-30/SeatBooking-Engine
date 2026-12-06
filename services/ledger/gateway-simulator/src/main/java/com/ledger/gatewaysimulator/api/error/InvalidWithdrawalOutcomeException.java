package com.ledger.gatewaysimulator.api.error;

/** The confirm request's outcome is missing or not one of CONFIRMED / FAILED (C7). Maps to 400. */
public class InvalidWithdrawalOutcomeException extends RuntimeException {
    public InvalidWithdrawalOutcomeException(String outcome) {
        super("Invalid withdrawal outcome '" + outcome + "': expected CONFIRMED or FAILED");
    }
}
