package com.ledger.ledgerservice.webhook;

import com.ledger.ledgerservice.merchant.MerchantContext;
import com.ledger.ledgerservice.merchant.ProviderError;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class WebhookController {

    private final WebhookDispatcher dispatcher;

    public WebhookController(WebhookDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    /** The key is required like on every mutating call but not stored: a repeat just sends again. */
    @PostMapping("/v1/webhook-events/{id}/redeliver")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void redeliver(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                          @PathVariable("id") String id,
                          @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ProviderError(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        UUID eventId;
        try {
            eventId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new ProviderError(404, "NOT_FOUND");
        }
        if (!dispatcher.redeliver(merchant.merchantId(), eventId)) {
            throw new ProviderError(404, "NOT_FOUND");
        }
    }
}
