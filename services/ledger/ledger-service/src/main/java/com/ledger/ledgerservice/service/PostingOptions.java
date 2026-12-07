package com.ledger.ledgerservice.service;

import java.util.UUID;

/**
 * Optional, internal-only context for posting a transaction, threaded from
 * {@link TransactionService} into {@link TransactionPoster} without changing
 * {@code CreateTransactionRequest} (the public HTTP body) or the existing two/three-argument
 * method signatures used by the FX saga and tests.
 *
 * @param captureHoldId           the hold being captured by this posting (from Holds Service's
 *                                {@code X-Capture-Hold-Id} header), excluded from the debit
 *                                account's held balance so the capture is not blocked by its own
 *                                hold; null for ordinary postings
 * @param reversalOfTransactionId the original transaction this posting reverses; when set, the
 *                                link and the original's REVERSED status are written in the same
 *                                database transaction as the reversal's entries
 * @param refundOf                the charge this posting refunds (partly or fully); the posting
 *                                is refused if total refunds would exceed the charge
 * @param reference               merchant reference stored on the transaction row
 * @param metadataJson            JSON object stored on the transaction row
 * @param charge                  true makes the posted amount refundable up to its value
 */
public record PostingOptions(UUID captureHoldId, UUID reversalOfTransactionId, UUID refundOf,
                             String reference, String metadataJson, boolean charge) {

    public static final PostingOptions NONE = new PostingOptions(null, null, null, null, null, false);

    public static PostingOptions capturingHold(UUID captureHoldId) {
        return new PostingOptions(captureHoldId, null, null, null, null, false);
    }

    public static PostingOptions reversing(UUID originalTransactionId) {
        return new PostingOptions(null, originalTransactionId, null, null, null, false);
    }

    public static PostingOptions charging(String reference, String metadataJson) {
        return new PostingOptions(null, null, null, reference, metadataJson, true);
    }

    public static PostingOptions refunding(UUID chargeTxnId, String reference, String metadataJson) {
        return new PostingOptions(null, null, chargeTxnId, reference, metadataJson, false);
    }
}
