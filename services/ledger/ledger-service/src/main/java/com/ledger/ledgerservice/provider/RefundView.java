package com.ledger.ledgerservice.provider;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledger.ledgerservice.provider.RefundStore.Refund;

import java.util.UUID;

/**
 * A refund as the merchant sees it: {@code processing}, {@code succeeded} or {@code failed}. An
 * escalated one is still {@code processing}, with {@code attention}. Absent values are left out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RefundView(UUID refundId, UUID paymentId, String reference, String status, long amountMinor,
                         String currency, UUID ledgerTransactionId, String failureCode, boolean attention) {

    static String status(RefundStore.Status status) {
        return switch (status) {
            case SUCCEEDED -> "succeeded";
            case FAILED -> "failed";
            case PROCESSING, ESCALATED -> "processing";
        };
    }

    static RefundView of(Refund r) {
        return new RefundView(r.refundId(), r.paymentId(), r.reference(), status(r.status()), r.amountMinor(),
                r.currency(), r.ledgerTransactionId(), r.failureCode(), r.status() == RefundStore.Status.ESCALATED);
    }
}
