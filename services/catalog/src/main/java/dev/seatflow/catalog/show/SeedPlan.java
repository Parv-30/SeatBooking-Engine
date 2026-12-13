package dev.seatflow.catalog.show;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;

/** The bundled seed data (invented venues) and the shows it asks for at a given moment. */
public record SeedPlan(int daysAhead, int cutoffMinutes, int seatsPerRow, List<String> slots,
        Map<String, Long> prices, Map<String, List<Block>> layouts, List<Venue> venues) {

    public record Block(String tier, int rows) {}

    public record Venue(String id, String name, String city, String timezone, List<Screen> screens) {}

    public record Screen(String id, String name, String layout, String hotSlot) {}

    public record Seat(String seatId, String row, int number, String tier) {}

    /** One show the plan wants; {@code turn} picks its movie and depends only on screen, day and slot. */
    public record Planned(Screen screen, Instant startsAt, Instant cutoff, boolean hot, long turn) {}

    /** Rows A.., front to back in the order of the blocks: the ids seat-cli also generates. */
    public List<Seat> seats(String layout) {
        List<Seat> out = new ArrayList<>();
        int row = 0;
        for (Block block : layouts.get(layout)) {
            for (int r = 0; r < block.rows(); r++, row++) {
                String label = String.valueOf((char) ('A' + row)); // at most 26 rows, checked at load
                for (int n = 1; n <= seatsPerRow; n++) {
                    out.add(new Seat(label + n, label, n, block.tier()));
                }
            }
        }
        return out;
    }

    /** Every slot of the coming days, in each venue's time zone, whose booking cutoff is still ahead. */
    public List<Planned> upcoming(Instant now) {
        List<Planned> out = new ArrayList<>();
        int screenIndex = 0;
        for (Venue venue : venues) {
            ZoneId zone = ZoneId.of(venue.timezone());
            LocalDate today = LocalDate.ofInstant(now, zone);
            for (Screen screen : venue.screens()) {
                for (int d = 0; d < daysAhead; d++) {
                    LocalDate day = today.plusDays(d);
                    for (int s = 0; s < slots.size(); s++) {
                        String slot = slots.get(s);
                        Instant startsAt = ZonedDateTime.of(day, LocalTime.parse(slot), zone).toInstant();
                        Instant cutoff = startsAt.minus(Duration.ofMinutes(cutoffMinutes));
                        if (cutoff.isAfter(now)) {
                            out.add(new Planned(screen, startsAt, cutoff, slot.equals(screen.hotSlot()),
                                    day.toEpochDay() * slots.size() + s + screenIndex));
                        }
                    }
                }
                screenIndex++;
            }
        }
        return out;
    }

    public static SeedPlan load() {
        try (InputStream in = new ClassPathResource("seed-plan.json").getInputStream()) {
            SeedPlan plan = new ObjectMapper().readValue(in, SeedPlan.class);
            plan.layouts().values().forEach(blocks -> {
                if (blocks.stream().mapToInt(Block::rows).sum() > 26
                        || blocks.stream().anyMatch(b -> !plan.prices().containsKey(b.tier()))) {
                    throw new IllegalStateException("seed plan: a layout has too many rows or an unpriced tier");
                }
            });
            return plan;
        } catch (IOException e) {
            throw new IllegalStateException("seed plan cannot be read", e);
        }
    }
}
