package dev.seatflow.catalog.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.seatflow.platform.admin.ApiException;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** The rules around the queries; the queries themselves are PricingIT's job. */
class PricingControllerTest {

    @Test
    void onlyBookingMayCallWithAnyMethod() {
        var rule = PricingController.bookingOnly();
        assertThat(rule.method()).isNull();
        assertThat(rule.path()).isEqualTo("/internal/v1/shows/*/pricing");
        assertThat(rule.callers()).containsExactly("seatflow-booking");
    }

    @Test
    void aShowIsClosedFromItsCutoffOn() {
        Instant cutoff = Instant.parse("2026-12-13T10:00:00Z");
        assertThat(PricingController.status(cutoff.minusMillis(1), cutoff)).isEqualTo("ON_SALE");
        assertThat(PricingController.status(cutoff, cutoff)).isEqualTo("CLOSED");
        assertThat(PricingController.status(cutoff.plusSeconds(1), cutoff)).isEqualTo("CLOSED");
    }

    @Test
    void anIdThatIsNoUuidIsUnknownWithoutAskingTheDatabase() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var controller = new PricingController(jdbc, Clock.systemUTC());
        assertThatThrownBy(() -> controller.pricing("nope"))
                .isInstanceOf(ApiException.class).hasMessage("SHOW_NOT_FOUND");
        verifyNoInteractions(jdbc);
    }
}
