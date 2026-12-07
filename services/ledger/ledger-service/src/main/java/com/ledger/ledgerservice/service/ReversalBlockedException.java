package com.ledger.ledgerservice.service;

import java.util.UUID;

/** A refunded charge, or a refund itself, cannot be reversed: that would return money twice. */
public class ReversalBlockedException extends RuntimeException {
    public ReversalBlockedException(UUID transactionId) {
        super("Cannot reverse a refunded charge or a refund: " + transactionId);
    }
}
