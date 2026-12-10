package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.booking.app.TicketConflictException;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * V5: at most one live ticket per (show, seat). A confirm that hits it never leaves a CONFIRMED booking without
 * tickets: nothing commits, the step stops and alerts, and a person decides (Seat says this booking owns the seat, so
 * refunding it automatically could take a paid seat from its rightful owner).
 */
@Testcontainers
class TicketConflictIT {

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

    @Test
    void aSeatWithAnotherLiveTicketLeavesTheBookingConfirmingAndAlerts() throws Exception {
        UUID first = h.confirming("hold-first", "A1");
        h.runner().runNow(first, CheckoutHarness.shortWait());
        assertThat(h.status(first)).isEqualTo("CONFIRMED");
        assertThatThrownBy(() -> h.jdbc.update("INSERT INTO ticket (ticket_id, booking_id, show_id, seat_id, status) "
                + "VALUES (?, ?, 'show-1', 'A1', 'UNUSED')", UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("ticket_one_live_per_seat");

        UUID second = h.confirming("hold-second", "A1", "A2");
        double alerts = h.alerts("ticket_conflict");

        h.runner().runNow(second, CheckoutHarness.shortWait());

        assertThat(h.status(second)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.tickets(second)).as("not even the seat without a conflict").isZero();
        assertThat(h.events(second)).doesNotContain("BookingConfirmed", "TicketsIssued", "BookingCompensating");
        assertThat(h.saga(second)).containsEntry("status", "STUCK").containsEntry("last_error_code", "TICKET_CONFLICT");
        assertThat(h.alerts("ticket_conflict")).isEqualTo(alerts + 1);

        // Seat's event meets the same wall: it is impossible (dead-lettered), not retried for ever
        long inbox = h.jdbc.queryForObject("SELECT count(*) FROM processed_event", Long.class);
        assertThatThrownBy(() -> h.deliver(Events.seatsConfirmed(second, h.versions(second))))
                .isInstanceOf(TicketConflictException.class);
        assertThat(h.status(second)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.jdbc.queryForObject("SELECT count(*) FROM processed_event", Long.class)).isEqualTo(inbox);

        // an operator voids the wrong ticket and requeues the step: it completes
        h.jdbc.update("UPDATE ticket SET status = 'VOID' WHERE booking_id = ?", first);
        new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class)).executeWithoutResult(
                s -> h.app.getBean(SagaStore.class).requeue(second, Step.CONFIRM_SEATS));
        h.runner().runNow(second, CheckoutHarness.shortWait());

        assertThat(h.status(second)).isEqualTo("CONFIRMED");
        assertThat(h.tickets(second)).isEqualTo(2);
    }
}
