package com.ledger.ledgerservice.webhook;

import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.UUID;

/**
 * The webhook as sent. It is serialized once, when it is enqueued, and the stored text is what every
 * attempt signs and sends, so it does not depend on the application's JSON settings.
 */
public record WebhookBody(UUID id, String type, String createdAt, WebhookData data) {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    static String json(UUID id, String type, Instant createdAt, WebhookData data) {
        return JSON.writeValueAsString(new WebhookBody(id, type, createdAt.toString(), data));
    }
}
