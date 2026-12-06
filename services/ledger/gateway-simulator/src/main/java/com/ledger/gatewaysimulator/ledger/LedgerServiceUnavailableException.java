package com.ledger.gatewaysimulator.ledger;

/**
 * Ledger Service could not give a definitive answer: connection failure, timeout, 5xx, or an
 * unexpected response. The outcome is unknown, so callers must leave their own state retryable
 * (every ledger call carries a deterministic Idempotency-Key, so a retry is safe). Mapped to 503.
 */
public class LedgerServiceUnavailableException extends RuntimeException {
    public LedgerServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    public LedgerServiceUnavailableException(String message) {
        super(message);
    }
}
