package com.ledger.ledgerservice.webhook;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;
import java.util.UUID;

/**
 * The {@code data} of a webhook, in the order of the contract. It has no field for a customer.
 * Absent values are left out; {@code metadata} is always an object.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WebhookData(UUID objectId, UUID paymentId, String reference, String status, boolean attention,
                          long amountMinor, String currency, String method, UUID ledgerTransactionId,
                          String failureCode, Map<String, String> metadata) {

    public WebhookData {
        metadata = metadata == null ? Map.of() : metadata;
    }
}
