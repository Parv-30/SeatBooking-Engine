package dev.seatflow.catalog.show;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Venues, screens and their seat layouts. Insert-only: a screen that exists is left as it is. */
@Component
public class VenueStore {

    private final JdbcTemplate jdbc;

    public VenueStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void ensure(SeedPlan plan) {
        for (SeedPlan.Venue venue : plan.venues()) {
            jdbc.update("INSERT INTO venue (venue_id, name, city, timezone) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT DO NOTHING", venue.id(), venue.name(), venue.city(), venue.timezone());
            for (SeedPlan.Screen screen : venue.screens()) {
                int inserted = jdbc.update("INSERT INTO screen (screen_id, venue_id, name, layout_version) "
                        + "VALUES (?, ?, ?, 1) ON CONFLICT DO NOTHING", screen.id(), venue.id(), screen.name());
                if (inserted == 0) {
                    continue; // shows on sale use these seats
                }
                jdbc.batchUpdate("INSERT INTO seat_template (screen_id, seat_id, row_label, seat_number, tier) "
                        + "VALUES (?, ?, ?, ?, ?)",
                        plan.seats(screen.layout()).stream()
                                .map(s -> new Object[] {screen.id(), s.seatId(), s.row(), s.number(), s.tier()})
                                .toList());
            }
        }
    }
}
