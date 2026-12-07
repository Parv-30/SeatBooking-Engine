package com.ledger.gatewaysimulator.card;

/** The token is unknown, expired, or already used by another operation. */
public class InvalidTokenException extends RuntimeException {

    public InvalidTokenException() {
        super("Card token is not usable");
    }
}
