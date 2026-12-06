package com.ledger.ledgerservice.security;

/** The {@code Authorization} header was present but did not carry a valid token: 401. */
public class InvalidTokenException extends RuntimeException {
    public InvalidTokenException(String message) {
        super(message);
    }
}
