package dev.seatflow.platform.inbox;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deduplicates on eventId (project-rules.md invariant 8): the {@code processed_event} row and the business
 * change commit together or not at all.
 */
public class InboxGuard {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public InboxGuard(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
    }

    /** Runs {@code change} unless this consumer already processed the event; false for a duplicate. */
    public boolean once(String consumer, UUID eventId, Runnable change) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            // A concurrent duplicate waits here for the first transaction to finish.
            int inserted = jdbc.update(
                    "INSERT INTO processed_event (consumer, event_id) VALUES (?, ?) "
                            + "ON CONFLICT (consumer, event_id) DO NOTHING",
                    consumer, eventId);
            if (inserted == 0) {
                return false;
            }
            change.run();
            return true;
        }));
    }
}
