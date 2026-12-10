package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F16 (B13): an outcome still unknown at the deadline releases the seats and refunds a late capture. */
@Testcontainers
class UnknownDeadlineIT {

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

    private UUID unknown(String hold) throws Exception {
        UUID id = h.paying(hold, "A1", "A2");
        h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));
        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
        return id;
    }

    /** reservedUntil + the 15 min hard cap - the 60 s margin. */
    @Test
    void theDeadlineIsFourteenMinutesAfterTheReservation() throws Exception {
        UUID id = unknown("hold-ud-boundary");

        Sweeps.atOneInstant(h, () -> {
            h.reservedUntilIn(id, "-839.999 seconds");
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
            h.reservedUntilIn(id, "-840 seconds");
            h.deadlines().tick();
            assertThat(h.status(id)).isEqualTo("COMPENSATING");
        });
    }

    @Test
    void pastTheDeadlineTheBookingCompensatesAndALateSettlementStaysThere() throws Exception {
        UUID id = unknown("hold-ud");
        h.jdbc.update("UPDATE booking SET card_token = 'tok_notyetcleared' WHERE booking_id = ?", id);
        h.reservedUntilIn(id, "-14 minutes");

        h.deadlines().tick();
        h.deadlines().tick();

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id)).containsEntry("status_reason", "UNKNOWN_DEADLINE").containsEntry("card_token", null);
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("release_reason", "UNKNOWN_DEADLINE");
        assertThat(h.count(id, "PaymentResolved")).isEqualTo(1);
        assertThat(h.payload(id, "PaymentResolved").path("resolution").asText()).isEqualTo("ABANDONED");
        assertThat(h.payload(id, "BookingCompensating").path("reason").asText()).isEqualTo("UNKNOWN_DEADLINE");
        assertThat(h.payload(id, "BookingCompensating").path("amountPaise").asLong()).isEqualTo(h.amount(id));

        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false));
        h.sweepUntilQuiet(5);

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
        assertThat(h.seat.rows(id)).isEmpty();
        assertThat(h.seat.confirmCalls(id)).isEmpty();
        assertThat(h.tickets(id)).isZero();
    }
}
