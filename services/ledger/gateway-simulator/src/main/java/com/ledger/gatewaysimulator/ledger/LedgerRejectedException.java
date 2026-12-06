package com.ledger.gatewaysimulator.ledger;

/**
 * Ledger Service definitively refused the transaction (400, 403, 404, 409 or 422): retrying the
 * same request will not succeed. Deposits treat this as REJECTED (H14); elsewhere it maps to 502.
 */
public class LedgerRejectedException extends RuntimeException {

    private final int statusCode;
    private final String responseBody;

    public LedgerRejectedException(int statusCode, String responseBody, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.responseBody = responseBody;
    }

    public int getStatusCode() { return statusCode; }
    public String getResponseBody() { return responseBody; }
}
