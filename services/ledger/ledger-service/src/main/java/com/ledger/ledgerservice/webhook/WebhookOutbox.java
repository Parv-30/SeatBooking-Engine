package com.ledger.ledgerservice.webhook;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/** Records a webhook in the caller's transaction, so it exists exactly if the change it reports does. */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class WebhookOutbox {

    private final JdbcTemplate jdbc;

    public WebhookOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return the event id, the same on every delivery of this event */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueue(String merchantId, String type, WebhookData data) {
        UUID id = UUID.randomUUID();
        // The transaction time, which is also the row's created_at.
        OffsetDateTime now = jdbc.queryForObject("SELECT now()", OffsetDateTime.class);
        jdbc.update("INSERT INTO webhook_event (id, merchant_id, type, body) VALUES (?, ?, ?, ?)",
                id, merchantId, type,
                WebhookBody.json(id, type, now.toInstant().truncatedTo(ChronoUnit.SECONDS), data));
        return id;
    }
}
