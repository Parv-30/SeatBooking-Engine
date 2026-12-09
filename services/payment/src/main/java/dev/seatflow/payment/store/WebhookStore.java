package dev.seatflow.payment.store;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Webhook bookkeeping: the quarantine of authentic notifications that cannot be applied, and the inbox lookup. */
@Repository
public class WebhookStore {

    private final JdbcTemplate jdbc;

    public WebhookStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether this consumer already processed the event (the inbox row of the business transaction). */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean processed(String consumer, UUID eventId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM processed_event WHERE consumer = ? AND event_id = ?)", Boolean.class,
                consumer, eventId));
    }

    /**
     * Keeps an authentic notification that was not applied, for manual action or redelivery after a fix. It never
     * writes an inbox row. A redelivery of the same notification for the same reason adds nothing while the first
     * is still open.
     *
     * @return true when a row was added
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean quarantine(UUID eventId, String reason, String rawBody) {
        if (eventId != null && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM webhook_quarantine "
                + "WHERE event_id = ? AND reason = ? AND handled_at IS NULL)", Boolean.class, eventId, reason))) {
            return false;
        }
        jdbc.update("INSERT INTO webhook_quarantine (event_id, reason, raw_body) VALUES (?, ?, ?)", eventId, reason,
                rawBody);
        return true;
    }
}
