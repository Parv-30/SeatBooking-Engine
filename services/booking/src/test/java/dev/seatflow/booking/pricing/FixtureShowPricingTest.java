package dev.seatflow.booking.pricing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.platform.admin.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class FixtureShowPricingTest {

    private static final Instant LOAD = Instant.parse("2026-12-10T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(LOAD, ZoneOffset.UTC);

    private static String show(String extra) {
        return "{\"shows\":{\"s1\":{\"showVersion\":2,\"status\":\"ON_SALE\",\"venueTz\":\"Asia/Kolkata\","
                + "\"currency\":\"INR\",\"tiers\":{\"GOLD\":25000},\"seatTiers\":{\"A1\":\"GOLD\"}" + extra + "}}}";
    }

    @Test
    void startsInHoursIsResolvedOnceAtLoad() {
        FixtureShowPricing pricing = FixtureShowPricing.fromJson(show(",\"startsInHours\":72"), CLOCK);
        ShowPricing found = pricing.get("s1");
        assertThat(found.startsAtUtc()).isEqualTo(Instant.parse("2026-12-13T10:00:00Z"));
        assertThat(found.showVersion()).isEqualTo(2);
        assertThat(found.tiers()).containsEntry("GOLD", 25000L);
        assertThat(found.seatTiers()).containsEntry("A1", "GOLD");
        assertThat(found.onSale()).isTrue();
        assertThat(pricing.get("s1").startsAtUtc()).isEqualTo(found.startsAtUtc());
    }

    @Test
    void anAbsoluteStartIsKept() {
        ShowPricing found = FixtureShowPricing.fromJson(show(",\"startsAtUtc\":\"2030-01-01T10:00:00Z\""), CLOCK).get("s1");
        assertThat(found.startsAtUtc()).isEqualTo(Instant.parse("2030-01-01T10:00:00Z"));
    }

    @Test
    void anUnknownShowIs404ShowNotFound() {
        FixtureShowPricing pricing = FixtureShowPricing.fromJson(show(",\"startsInHours\":1"), CLOCK);
        assertThatThrownBy(() -> pricing.get("nope")).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(404);
            assertThat(e.code()).isEqualTo("SHOW_NOT_FOUND");
        });
        assertThatThrownBy(() -> pricing.get(null)).isInstanceOf(ApiException.class);
    }

    @Test
    void aBadFileStopsTheLoad() {
        for (String bad : new String[] {show(""), show(",\"startsInHours\":1,\"startsAtUtc\":\"2030-01-01T10:00:00Z\""),
                show(",\"startsInHours\":1,\"extra\":1"),
                show(",\"startsInHours\":1").replace("25000", "0"),
                show(",\"startsInHours\":1").replace("25000", "100000001"),
                show(",\"startsInHours\":1").replace("25000", "2.5"),
                show(",\"startsInHours\":1").replace("\"A1\":\"GOLD\"", "\"A1\":\"PLATINUM\""),
                show(",\"startsInHours\":1").replace("INR", "USD"),
                show(",\"startsInHours\":1").replace("Asia/Kolkata", "Mars/Olympus"),
                "{\"shows\":[]}", "nope"}) {
            assertThatThrownBy(() -> FixtureShowPricing.fromJson(bad, CLOCK)).as(bad)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void theBundledFixtureLoads() {
        FixtureShowPricing bundled = new FixtureShowPricing("", CLOCK);
        assertThat(bundled.get("show-demo-1").tiers()).containsKeys("GOLD", "SILVER");
    }
}
