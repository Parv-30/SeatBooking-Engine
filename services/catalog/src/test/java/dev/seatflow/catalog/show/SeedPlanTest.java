package dev.seatflow.catalog.show;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.events.PayloadValidator;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SeedPlanTest {

    /** 2026-12-13 12:00 in Asia/Kolkata. */
    private static final Instant NOON = Instant.parse("2026-12-13T06:30:00Z");

    private final SeedPlan plan = SeedPlan.load();

    @Test
    void layoutsAreRowsOfTwentyWithTheSeatIdsSeatGenerates() {
        List<SeedPlan.Seat> standard = plan.seats("standard");
        assertThat(standard).hasSize(120);
        assertThat(standard.get(0)).isEqualTo(new SeedPlan.Seat("A1", "A", 1, "PREMIUM"));
        assertThat(standard.get(20).seatId()).isEqualTo("B1");
        assertThat(standard.get(119)).isEqualTo(new SeedPlan.Seat("F20", "F", 20, "SILVER"));
        assertThat(plan.seats("large")).hasSize(500)
                .allSatisfy(s -> assertThat(s.seatId()).matches("[A-Za-z0-9_.:-]{1,32}"))
                .extracting(SeedPlan.Seat::seatId).doesNotHaveDuplicates().endsWith("Y20");
    }

    @Test
    void aWeekOfFutureSlotsForEveryScreen() {
        List<SeedPlan.Planned> upcoming = plan.upcoming(NOON);

        // 6 screens x 4 slots x 7 days, less today's 10:00
        assertThat(upcoming).hasSize(6 * 4 * 7 - 6)
                .allSatisfy(p -> assertThat(p.cutoff()).isAfter(NOON).isEqualTo(p.startsAt().minusSeconds(15 * 60)));
        assertThat(upcoming.get(0).startsAt()).isEqualTo(Instant.parse("2026-12-13T08:30:00Z")); // 14:00 local
        assertThat(upcoming).filteredOn(SeedPlan.Planned::hot).hasSize(7)
                .allSatisfy(p -> assertThat(p.screen().id()).isEqualTo("mum-lumen-2"));
    }

    @Test
    void aSlotAtItsCutoffIsNotSeededAnyMore() {
        Instant cutoffOfTwoPm = Instant.parse("2026-12-13T08:15:00Z");
        assertThat(plan.upcoming(cutoffOfTwoPm)).hasSize(6 * 4 * 7 - 12);
        assertThat(plan.upcoming(cutoffOfTwoPm.minusSeconds(1))).hasSize(6 * 4 * 7 - 6);
    }

    @Test
    void theSameShowKeepsItsMovieTurnWheneverItIsPlanned() {
        SeedPlan.Planned later = plan.upcoming(NOON.plusSeconds(86_400)).get(0);
        assertThat(plan.upcoming(NOON)).contains(later);
    }

    @Test
    void theEventPayloadMatchesTheShowUpsertedSchema() throws Exception {
        List<String> seats = plan.seats("large").stream().map(SeedPlan.Seat::seatId).toList();
        String payload = ShowSeeder.payload(UUID.randomUUID(), true, seats);
        assertThat(PayloadValidator.validate("ShowUpserted", new ObjectMapper().readTree(payload))).isEmpty();
    }
}
