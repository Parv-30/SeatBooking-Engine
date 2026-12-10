package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * RFC 0002 M1: both consumers of Booking get one event several times, at once and after, and change the business once.
 * The grid would also absorb many duplicates, so each case also proves the redelivery never reached it: no stale
 * trigger is counted and no second alert is raised.
 */
@Testcontainers
class InboxIT {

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
        h.voidAllTickets();
    }

    private static double stale() {
        return h.app.getBean(MeterRegistry.class).find("booking_stale_triggers_total").counters().stream()
                .mapToDouble(c -> c.count()).sum();
    }

    /** Two deliveries at the same moment and one later; one inbox row, and nothing else happened for the extras. */
    private void thrice(String group, ConsumerRecord<String, byte[]> record) throws Exception {
        double before = stale();
        Callable<Object> deliver = () -> {
            h.deliver(record);
            return null;
        };
        Sweeps.together(List.of(deliver, deliver));
        h.deliver(record);
        UUID eventId = UUID.fromString(new ObjectMapper().readTree(record.value()).path("eventId").asText());
        assertThat(h.jdbc.queryForList("SELECT consumer FROM processed_event WHERE event_id = ?", String.class, eventId))
                .containsExactly(group);
        assertThat(stale()).as("a duplicate reached the booking grid").isEqualTo(before);
    }

    private void payment(ConsumerRecord<String, byte[]> record) throws Exception {
        thrice("booking-service-payment", record);
    }

    private void seat(ConsumerRecord<String, byte[]> record) throws Exception {
        thrice("booking-service-seat", record);
    }

    @Test
    void thePaymentConsumer() throws Exception {
        UUID settled = h.paying("hold-in-settled", "A1", "A2");
        payment(Events.settled(settled, h.paymentId(settled), h.amount(settled), false));
        assertThat(h.status(settled)).isEqualTo("CONFIRMING_SEATS");

        UUID unknown = h.paying("hold-in-unknown", "A1", "A2");
        payment(Events.outcomeUnknown(unknown, h.paymentId(unknown)));
        assertThat(h.count(unknown, "PaymentUnknown")).isEqualTo(1);

        UUID failed = h.paying("hold-in-failed", "A1", "A2");
        payment(Events.failed(failed, h.paymentId(failed), "CARD_DECLINED"));
        assertThat(h.count(failed, "BookingFailed")).isEqualTo(1);

        UUID mismatched = h.paying("hold-in-mismatch", "A1", "A2");
        payment(Events.mismatched(mismatched, h.paymentId(mismatched), h.amount(mismatched), 100, "INR"));
        assertThat(h.count(mismatched, "BookingCompensating")).isEqualTo(1);

        payment(Events.refund("RefundCreated", mismatched, h.paymentId(mismatched), 100));
        assertThat(h.status(mismatched)).isEqualTo("REFUND_PENDING");
        payment(Events.refund("RefundUnknown", mismatched, h.paymentId(mismatched), 100));
        payment(Events.refund("RefundRetried", mismatched, h.paymentId(mismatched), 100));
        double alerts = h.alerts("refund_escalated");
        payment(Events.refundEscalated(mismatched, h.paymentId(mismatched)));
        payment(Events.refundRejected(mismatched, h.paymentId(mismatched), 100));
        assertThat(h.alerts("refund_escalated")).as("one alert per event, not per delivery").isEqualTo(alerts + 2);
        payment(Events.refundSettled(mismatched, h.paymentId(mismatched), 100));
        assertThat(h.count(mismatched, "BookingRefunded")).isEqualTo(1);
    }

    @Test
    void theSeatConsumer() throws Exception {
        UUID confirmed = h.confirming("hold-in-confirmed", "A1", "A2");
        seat(Events.seatsConfirmed(confirmed, h.versions(confirmed)));
        assertThat(h.status(confirmed)).isEqualTo("CONFIRMED");
        assertThat(h.tickets(confirmed)).isEqualTo(2);
        assertThat(h.count(confirmed, "BookingConfirmed")).isEqualTo(1);

        UUID expired = h.awaitingPayment("hold-in-expired", "B1", "B2");
        seat(Events.seatsExpired(expired, h.versions(expired)));
        assertThat(h.count(expired, "BookingExpired")).isEqualTo(1);

        UUID cancelled = h.awaitingPayment("hold-in-released", "B1", "B2");
        h.jdbc.update("UPDATE booking SET status = 'CANCELLATION_PENDING', cancellation = '{\"refundPaise\":90}'::jsonb, "
                + "version = version + 1 WHERE booking_id = ?", cancelled);
        seat(Events.seatsReleased(cancelled, h.versions(cancelled), "CANCELLED"));
        assertThat(h.status(cancelled)).isEqualTo("CANCELLED");
        assertThat(h.count(cancelled, "BookingCancelled")).isEqualTo(1);
    }
}
