package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 6.2: CreateBooking makes one inline reserve attempt (3 s budget); a failure is left to the sweep. */
@Testcontainers
class InlineReserveIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES, "--booking.saga.inline-budget=3s");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @Test
    void theCreateAnswerFindsTheSeatsAlreadyReserved() throws Exception {
        UUID id = h.create("hold-inline-1", "A1", "A2");

        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.seat.rows(id)).hasSize(2);
        assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString())))
                .hasSize(1);
    }

    @Test
    void aSeatThatIsDownDoesNotFailTheCreate() throws Exception {
        h.seat.queueReserve("reserve-generation-recovering");

        UUID id = h.create("hold-inline-2", "A1");

        assertThat(h.status(id)).as("created, reserve pending: the client polls").isEqualTo("RESERVING_SEATS");
        h.makeDue(id);
        h.sweepUntilQuiet(3);
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
    }

    @Test
    void thePayAnswerFindsThePaymentAlreadyAccepted() throws Exception {
        UUID id = h.create("hold-inline-3", "B1");

        assertThat(h.pay(CheckoutHarness.USER, id, "tok_inline0001").status()).isEqualTo(202);

        assertThat(h.payment.creates(id)).hasSize(1);
        assertThat(h.booking(id)).containsEntry("payment_id", h.payment.paymentOf(id)).containsEntry("card_token", null);
        assertThat(h.saga(id)).containsEntry("step", "START_PAYMENT").containsEntry("status", "DONE");
    }
}
