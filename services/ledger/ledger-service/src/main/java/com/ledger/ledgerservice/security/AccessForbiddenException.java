package com.ledger.ledgerservice.security;

/** The caller is authenticated but not allowed to perform this action: 403. */
public class AccessForbiddenException extends RuntimeException {
    public AccessForbiddenException(String message) {
        super(message);
    }
}
