package com.ledger.ledgerservice.fx;

/** Same idempotency key re-used with a different request body. Mapped to HTTP 409. */
public class FxIdempotencyConflictException extends RuntimeException {
    public FxIdempotencyConflictException(String idempotencyKey) {
        super("Idempotency key already used for a different cross-currency transfer request: "
                + idempotencyKey);
    }
}
