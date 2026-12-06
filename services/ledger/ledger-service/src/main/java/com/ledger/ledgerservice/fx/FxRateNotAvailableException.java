package com.ledger.ledgerservice.fx;

/** FX Service has no rate for the requested pair (it answered 4xx). Mapped to HTTP 422. */
public class FxRateNotAvailableException extends RuntimeException {
    public FxRateNotAvailableException(String baseCurrency, String quoteCurrency, String detail) {
        super("No FX rate available for " + baseCurrency + "/" + quoteCurrency
                + (detail == null || detail.isBlank() ? "" : ": " + detail));
    }
}
