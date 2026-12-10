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

/** RFC 0002 M2 and M3: Kafka order is never assumed. */
@Testcontainers
class EventOrderingIT {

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
    void expiryVsSettle() throws Exception {
        // expiry first: B12, then the settlement is only remembered
        UUID first = h.paying("hold-expiry-first", "A1", "A2");
        var versions = h.versions(first);
        h.seat.expire(first);
        h.deliver(Events.seatsExpired(first, versions));
        assertThat(h.status(first)).isEqualTo("COMPENSATING");
        h.deliver(Events.settled(first, h.paymentId(first), h.amount(first), false));

        // settlement first: B6, the late expiry is stale, and Seat answers the confirm with RESERVATION_LOST
        UUID second = h.paying("hold-settle-first", "B1", "B2");
        h.deliver(Events.settled(second, h.paymentId(second), h.amount(second), false));
        h.seat.expire(second);
        h.deliver(Events.seatsExpired(second, h.versions(second)));
        assertThat(h.status(second)).isEqualTo("CONFIRMING_SEATS");

        h.sweepUntilQuiet(5);

        for (UUID id : new UUID[] {first, second}) {
            assertThat(h.status(id)).isEqualTo("COMPENSATING");
            assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
            assertThat(h.events(id)).contains("BookingCompensating").doesNotContain("BookingConfirmed");
            assertThat(h.tickets(id)).isZero();
        }
        assertThat(h.seat.confirmCalls(first)).isEmpty();
    }

    @Test
    void refundFirst() throws Exception {
        UUID id = h.paying("hold-refund-first", "A1", "A2");
        h.deliver(Events.failed(id, h.paymentId(id), "CARD_DECLINED"));
        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");

        h.deliver(Events.refundSettled(id, h.paymentId(id), h.amount(id)));

        assertThat(h.status(id)).isEqualTo("REFUNDED");
        assertThat(h.payload(id, "BookingRefunded").path("refundedPaise").asLong()).isEqualTo(h.amount(id));
        // the settlement the refund overtook, and a late refund creation, change nothing
        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), true));
        h.deliver(Events.refund("RefundCreated", id, h.paymentId(id), h.amount(id)));
        assertThat(h.status(id)).isEqualTo("REFUNDED");
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED");
        assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
    }

    @Test
    void refundBeforeMismatch() throws Exception {
        UUID id = h.paying("hold-refund-before-mismatch", "A1", "A2");
        h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));
        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
        var early = Events.refund("RefundCreated", id, h.paymentId(id), 100);
        long inbox = h.jdbc.queryForObject("SELECT count(*) FROM processed_event", Long.class);

        h.deliver(early); // ignored, not dead-lettered: no exception, and the inbox row commits

        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(h.booking(id)).containsEntry("refund_status", null);
        assertThat(h.jdbc.queryForObject("SELECT count(*) FROM processed_event", Long.class)).isEqualTo(inbox + 1);

        h.deliver(Events.mismatched(id, h.paymentId(id), h.amount(id), 100, "INR"));
        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.payload(id, "PaymentResolved").path("resolution").asText()).isEqualTo("ABANDONED");
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("release_reason", "PAYMENT_MISMATCH");
    }

    @Test
    void settledWhileCompensating() throws Exception {
        UUID id = h.paying("hold-settled-compensating", "A1", "A2");
        var versions = h.versions(id);
        h.seat.expire(id);
        h.deliver(Events.seatsExpired(id, versions));
        assertThat(h.booking(id).get("payment_settled_at")).isNull();
        var settlement = Events.settled(id, h.paymentId(id), h.amount(id), false);

        h.deliver(settlement);
        h.deliver(Events.failed(id, h.paymentId(id), "BOOKING_CLOSED"));

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
        assertThat(h.events(id)).doesNotContain("BookingFailed");
    }

    /** With no money taken, PaymentFailed while compensating is B21. */
    @Test
    void failedWhileCompensatingWithoutASettlementIsB21() throws Exception {
        UUID id = h.paying("hold-b21", "A1", "A2");
        var versions = h.versions(id);
        h.seat.expire(id);
        h.deliver(Events.seatsExpired(id, versions));

        h.deliver(Events.failed(id, h.paymentId(id), "NO_PAYMENT"));

        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.payload(id, "BookingFailed").path("reason").asText()).isEqualTo("NO_PAYMENT");
    }

    @Test
    void aSettlementWithAMismatchedAmountAfterItsPaymentUnknownNeverConfirms() throws Exception {
        UUID id = h.paying("hold-wrong-amount", "A1", "A2");
        h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));

        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id) - 1, false));
        h.sweepUntilQuiet(3);

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.seat.confirmCalls(id)).isEmpty();
        assertThat(h.tickets(id)).isZero();
    }
}
