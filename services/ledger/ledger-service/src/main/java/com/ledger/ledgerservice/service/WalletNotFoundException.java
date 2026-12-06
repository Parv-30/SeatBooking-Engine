package com.ledger.ledgerservice.service;

import java.util.UUID;

/** A wallet group the caller may not see (or that does not exist for them): 404. */
public class WalletNotFoundException extends RuntimeException {
    public WalletNotFoundException(UUID groupId) {
        super("Wallet not found: " + groupId);
    }
}
