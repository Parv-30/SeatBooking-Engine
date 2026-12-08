package com.ledger.ledgerservice.provider;

import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * The body of {@code POST /v1/payments/{paymentId}/refunds}, read as strictly as a payment. As
 * there, {@link #parse} refuses only what identifies the request; bad metadata is left null and
 * refused when a new refund is to be created.
 *
 * @param metadata empty if absent, null if it is not an object of text values
 */
record CreateRefundRequest(String reference, long amountMinor, Map<String, String> metadata) {

    static CreateRefundRequest parse(String body) {
        JsonNode root = CreatePaymentRequest.json(body);
        String reference = CreatePaymentRequest.text(root, "reference");
        long amountMinor = CreatePaymentRequest.amount(root);
        if (!CreatePaymentRequest.isReference(reference)) {
            throw CreatePaymentRequest.invalid();
        }
        return new CreateRefundRequest(reference, amountMinor, CreatePaymentRequest.textMap(root.path("metadata")));
    }
}
