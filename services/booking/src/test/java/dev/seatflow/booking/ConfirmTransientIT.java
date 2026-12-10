package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F19: Seat down at confirm means wait and alert, never compensate (Seat may have committed). */
@Testcontainers
class ConfirmTransientIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES);
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @BeforeEach
    void clean() {
        h.voidAllTickets();
        h.app.getBean(CircuitBreakerRegistry.class).circuitBreaker("seat").reset();
    }

    @Test
    void seatDownKeepsTheBookingConfirmingUntilItAnswers() throws Exception {
        UUID id = h.confirming("hold-seat-down", "A1", "A2");
        h.seat.queueConfirm("status:503", "status:500", "status:429", "status:401");
        double alerts = h.alerts("confirm_pending_over_60s");

        for (int i = 0; i < 3; i++) {
            h.makeDue(id);
            h.runner().runNow(id, CheckoutHarness.shortWait());
        }
        assertThat(h.alerts("confirm_pending_over_60s")).as("not pending long enough yet").isEqualTo(alerts);
        h.jdbc.update("UPDATE booking SET updated_at = now() - interval '2 minutes' WHERE booking_id = ?", id);
        h.makeDue(id);
        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.seat.confirmCalls(id)).hasSize(4);
        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.saga(id)).containsEntry("status", "ACTIVE").containsEntry("retry_count", 4);
        assertThat(h.events(id)).doesNotContain("BookingCompensating", "BookingFailed");
        assertThat(h.seat.releaseCalls()).noneMatch(c -> c.path().endsWith(id.toString()));
        assertThat(h.alerts("confirm_pending_over_60s")).isEqualTo(alerts + 1);

        h.makeDue(id);
        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(h.tickets(id)).isEqualTo(2);
    }

    @Test
    void anAnswerOutsideTheContractStopsTheStepWithoutCompensating() throws Exception {
        UUID id = h.confirming("hold-seat-bug", "A1", "A2");
        h.seat.queueConfirm("status:400");

        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.saga(id)).containsEntry("status", "STUCK").containsEntry("last_error_code", "SEAT_CONTRACT");
        assertThat(h.events(id)).doesNotContain("BookingCompensating");

        h.deliver(Events.seatsConfirmed(id, h.versions(id))); // Seat says it did confirm

        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(h.saga(id)).as("the stuck step is closed").containsEntry("status", "DONE");
    }
}
