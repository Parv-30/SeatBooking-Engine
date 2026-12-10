package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.platform.inbox.ImpossibleEventException;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * RFC 0002 7.4: what makes the booking compensate (here Seat expiring its rows), the settlement and a failure arrive in
 * any order. It ends with the one 100% refund (money moved) or with nothing taken, and is never CONFIRMED.
 */
@Testcontainers
class CompensationEventOrderingIT {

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
    void freeTheSeats() {
        h.jdbc.update("UPDATE saga_state SET status = 'DONE'");
        h.voidAllTickets();
    }

    private static void sweepRefunds(UUID id) {
        h.jdbc.update("UPDATE booking SET updated_at = now() - interval '61 seconds' WHERE booking_id = ?", id);
        h.jdbc.update("DELETE FROM sweep_state WHERE booking_id = ?", id);
        h.refunds().tick();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSF", "CFS", "SCF", "SFC", "FCS", "FSC"})
    void everyOrderEndsWithTheOneFullRefund(String order) throws Exception {
        UUID id = h.paying("hold-co-" + order, "A1", "A2");
        UUID paymentId = h.paymentId(id);
        long amount = h.amount(id);
        var versions = h.versions(id);
        for (char event : order.toCharArray()) {
            switch (event) {
                case 'C' -> {
                    h.seat.expire(id);
                    h.deliver(Events.seatsExpired(id, versions));
                }
                case 'S' -> h.deliver(Events.settled(id, paymentId, amount, false));
                default -> {
                    try {
                        h.deliver(Events.failed(id, paymentId, "CARD_DECLINED"));
                    } catch (ImpossibleEventException contradiction) {
                        // a failure for a booking already confirming its seats goes to the dead-letter topic
                        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
                    }
                }
            }
        }
        h.runner().runNow(id, CheckoutHarness.shortWait()); // the confirm of expired rows answers RESERVATION_LOST
        h.sweepUntilQuiet(3);
        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        ObjectNode report = h.payment.report(id, "SETTLED", amount).put("refundForced", true)
                .put("ledgerTransactionId", UUID.randomUUID().toString());
        report.putObject("refund").put("refundId", UUID.randomUUID().toString()).put("status", "SETTLED")
                .put("amountPaise", amount);

        sweepRefunds(id);
        assertThat(h.status(id)).isEqualTo("REFUNDED"); // with every refund event lost, the sweep alone ends it
        h.deliver(Events.refundSettled(id, paymentId, amount)); // the late event changes nothing

        assertThat(h.status(id)).isEqualTo("REFUNDED");
        assertThat(h.payload(id, "BookingRefunded").path("refundedPaise").asLong()).isEqualTo(amount);
        assertThat(h.events(id)).contains("BookingCompensating").doesNotContain("BookingConfirmed", "RefundRequested");
        assertThat(h.tickets(id)).isZero();
    }

    @Test
    void withoutAPaymentItEndsAsNothingTaken() throws Exception {
        UUID id = h.paying("hold-co-none", "A1", "A2");
        h.deliver(Events.seatsExpired(id, h.versions(id)));
        h.deliver(Events.failed(id, UUID.randomUUID(), "NO_PAYMENT"));
        h.deliver(Events.failed(id, UUID.randomUUID(), "NO_PAYMENT"));

        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.booking(id)).containsEntry("status_reason", "NO_PAYMENT");
        assertThat(h.events(id)).doesNotContain("BookingConfirmed", "BookingRefunded");
        assertThat(h.count(id, "BookingFailed")).isEqualTo(1);
    }
}
