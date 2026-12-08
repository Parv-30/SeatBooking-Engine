package com.ledger.ledgerservice.webhook;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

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

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * The data of a webhook about a payment. The failure code and the attention flag are those of
     * the record, so after a change of either pass the payment as read again.
     */
    public static WebhookData of(ProviderPayment payment, String status, UUID ledgerTransactionId) {
        return of(payment.paymentId(), payment.paymentId(), payment.reference(), status, payment.attention(),
                payment.amountMinor(), payment.currency(), ledgerTransactionId, payment.failureCode(),
                payment.metadataJson());
    }

    /** The data of a webhook about a card object: a payment, or a refund of {@code paymentId}. */
    public static WebhookData of(UUID objectId, UUID paymentId, String reference, String status, boolean attention,
                                 long amountMinor, String currency, UUID ledgerTransactionId, String failureCode,
                                 String metadataJson) {
        return new WebhookData(objectId, paymentId, reference, status, attention, amountMinor, currency, "CARD",
                ledgerTransactionId, failureCode,
                JSON.readValue(metadataJson, new TypeReference<Map<String, String>>() {
                }));
    }
}
