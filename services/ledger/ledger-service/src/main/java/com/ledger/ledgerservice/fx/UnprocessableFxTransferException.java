package com.ledger.ledgerservice.fx;

/**
 * The request is well-formed but the transfer cannot be carried out (unsupported currency, no
 * clearing account, converted amount rounds to zero or overflows). Raised before any saga row
 * is created or any money moves. Mapped to HTTP 422.
 */
public class UnprocessableFxTransferException extends RuntimeException {
    public UnprocessableFxTransferException(String message) {
        super(message);
    }

    public UnprocessableFxTransferException(String message, Throwable cause) {
        super(message, cause);
    }
}
