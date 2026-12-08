package com.ledger.ledgerservice.provider;

import tools.jackson.databind.JsonNode;

/** The body of {@code POST /v1/payments/{paymentId}/retry-void}: how the money is to go back. */
final class RetryVoidRequest {

    static final String VOID = "VOID";
    static final String REFUND = "REFUND";

    private RetryVoidRequest() {
    }

    static String mode(String body) {
        JsonNode mode = CreatePaymentRequest.json(body).path("mode");
        if (mode.isString() && (VOID.equals(mode.stringValue()) || REFUND.equals(mode.stringValue()))) {
            return mode.stringValue();
        }
        throw CreatePaymentRequest.invalid();
    }
}
