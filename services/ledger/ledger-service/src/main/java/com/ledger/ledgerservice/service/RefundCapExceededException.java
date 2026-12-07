package com.ledger.ledgerservice.service;

import java.util.UUID;

/** The target is not a posted charge, or this refund would take total refunds above it. */
public class RefundCapExceededException extends RuntimeException {
    public RefundCapExceededException(UUID chargeTransactionId) {
        super("Refund exceeds what is refundable on transaction " + chargeTransactionId);
    }
}
