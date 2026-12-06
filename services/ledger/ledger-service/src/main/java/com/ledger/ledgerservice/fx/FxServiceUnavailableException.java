package com.ledger.ledgerservice.fx;

/** FX Service unreachable, timed out, returned 5xx or an unusable body. Mapped to HTTP 503. */
public class FxServiceUnavailableException extends RuntimeException {
    public FxServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
