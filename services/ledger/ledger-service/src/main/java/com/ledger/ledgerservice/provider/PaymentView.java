package com.ledger.ledgerservice.provider;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;

import java.util.UUID;

/**
 * A payment as the merchant sees it: {@code processing}, {@code succeeded} or {@code failed}.
 * Absent values are left out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentView(UUID paymentId, String reference, String status, long amountMinor, String currency,
                          MethodView method, UUID ledgerTransactionId, String failureCode,
                          long amountRefundedMinor, boolean attention) {

    public record MethodView(String type) {
    }

    static PaymentView of(ProviderPayment p) {
        String status = switch (p.status()) {
            case SUCCEEDED -> "succeeded";
            case FAILED -> "failed";
            case PROCESSING, CAPTURED, VOID_PENDING, VOID_ESCALATED -> "processing";
        };
        boolean attention = p.status() == Status.VOID_ESCALATED || "ESCALATED".equals(p.authVoidStatus());
        return new PaymentView(p.paymentId(), p.reference(), status, p.amountMinor(), p.currency(),
                new MethodView("CARD"), p.ledgerTransactionId(), p.failureCode(), p.refundedMinor(), attention);
    }
}
