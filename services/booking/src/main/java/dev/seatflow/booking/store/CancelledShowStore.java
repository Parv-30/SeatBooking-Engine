package dev.seatflow.booking.store;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The shows Catalog cancelled. Written once per show and never removed: a cancellation is final. */
@Repository
public class CancelledShowStore {

    private final JdbcTemplate jdbc;

    public CancelledShowStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A repeat of the event (the admin's way to send a lost one again) keeps the first row. */
    public void add(String showId, UUID eventId) {
        jdbc.update("INSERT INTO cancelled_show (show_id, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING", showId,
                eventId);
    }

    public boolean contains(String showId) {
        return eventId(showId).isPresent();
    }

    /** The event that cancelled the show: the cause of what Booking then does about it. */
    public Optional<UUID> eventId(String showId) {
        return jdbc.query("SELECT event_id FROM cancelled_show WHERE show_id = ?",
                (rs, n) -> rs.getObject("event_id", UUID.class), showId).stream().findFirst();
    }
}
