package com.ledger.ledgerservice.security;

/**
 * The token could not be verified for a reason that is not the token's fault (e.g. the
 * Keycloak JWK set could not be fetched): 503, so clients retry instead of logging out.
 */
public class TokenVerificationUnavailableException extends RuntimeException {
    public TokenVerificationUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
