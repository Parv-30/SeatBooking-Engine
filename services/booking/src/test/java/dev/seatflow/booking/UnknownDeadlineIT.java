package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.domain.Sweep;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import java.time.Duration;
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

    /** reservedUntil + 15 min hard cap - 60 s */
    private static final Duration AFTER = Duration.ofMinutes(14);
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

    @Test
    void theDeadlineIsFourteenMinutesAfterTheReservation() throws Exception {
        UUID id = unknown("hold-ud-boundary");

        assertThat(Sweeps.selects(h, Sweep.UNKNOWN_DEADLINE, AFTER, id, "reserved_until", "-840 seconds")).isTrue();
        assertThat(Sweeps.selects(h, Sweep.UNKNOWN_DEADLINE, AFTER, id, "reserved_until", "-839 seconds")).isFalse();

        h.reservedUntilIn(id, "-13 minutes");
        h.deadlines().tick();
        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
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
