package com.ledger.ledgerservice.fx;

/** The cross-currency transfer request itself is malformed or disallowed. Mapped to HTTP 400. */
public class InvalidCrossCurrencyTransferException extends RuntimeException {
    public InvalidCrossCurrencyTransferException(String message) {
        super(message);
    }
}
