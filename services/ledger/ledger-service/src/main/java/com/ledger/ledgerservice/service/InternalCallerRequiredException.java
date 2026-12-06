package com.ledger.ledgerservice.service;

/**
 * Thrown by the public {@code POST /transactions} endpoint when a request touches something only
 * platform services may use -- a clearing account (see
 * {@link TransactionPoster#isClearingAccount}) or a reserved internal Idempotency-Key prefix --
 * without the {@code X-Internal-Caller} header. The API gateway strips that header from every
 * external request, so only service-to-service calls can carry it. Mapped to 403.
 */
public class InternalCallerRequiredException extends RuntimeException {
    public InternalCallerRequiredException(String message) {
        super(message);
    }
}
