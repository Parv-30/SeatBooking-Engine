package com.ledger.ledgerservice.service;

/**
 * Thrown for a request that is malformed in a way Bean Validation on the HTTP DTO
 * cannot express (or that arrives through an in-process caller that bypasses it), e.g. debit
 * and credit being the same account, a non-positive amount, or an unknown status filter.
 * Mapped to 400.
 */
public class InvalidRequestException extends RuntimeException {
    public InvalidRequestException(String message) {
        super(message);
    }
}
