package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F17 and F32: money that settles for a dead booking is compensated, never confirmed. */
@Testcontainers
class LateSettlementIT {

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

    private static void assertCompensatingNeverConfirmed(UUID id) {
        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
        assertThat(h.booking(id)).containsEntry("card_token", null);
        assertThat(h.tickets(id)).isZero();
        assertThat(h.events(id)).doesNotContain("BookingConfirmed");
        assertThat(h.seat.confirmCalls(id)).isEmpty();
    }

    @Test
    void settlementAfterTheBookingExpired() throws Exception {
        UUID id = h.awaitingPayment("hold-late", "A1", "A2");
        h.deliver(Events.seatsExpired(id, h.versions(id))); // nobody asked to pay: B9
        assertThat(h.status(id)).isEqualTo("EXPIRED");
        assertThat(h.payload(id, "BookingExpired").path("reason").asText()).isEqualTo("SEATS_EXPIRED");
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("release_reason", "UNPAID_EXPIRY");
        double alerts = h.alerts("payment_mismatch");
        UUID paymentId = UUID.randomUUID();

        h.deliver(Events.settled(id, paymentId, h.amount(id), false));
        h.sweepUntilQuiet(3);

        assertCompensatingNeverConfirmed(id);
        assertThat(h.booking(id)).containsEntry("status_reason", "LATE_SETTLEMENT").containsEntry("payment_id", paymentId);
        assertThat(h.events(id)).contains("BookingCompensating").doesNotContain("PaymentResolved");
        assertThat(h.alerts("payment_mismatch")).isEqualTo(alerts + 1);
    }

    @Test
    void aForcedRefundSettlementForAFailedPayment() throws Exception {
        UUID id = h.paying("hold-p9", "B1", "B2");
        h.deliver(Events.failed(id, h.paymentId(id), "CARD_DECLINED"));
        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");

        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), true));
        h.sweepUntilQuiet(3);

        assertCompensatingNeverConfirmed(id);
        assertThat(h.saga(id)).as("the release of the failed payment still ran").containsEntry("status", "DONE");
        assertThat(h.seat.rows(id)).isEmpty();
    }
}
