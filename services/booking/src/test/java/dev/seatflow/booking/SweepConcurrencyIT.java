package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A consumer and a sweep working on one booking at the same time end in one consistent state. */
@Testcontainers
class SweepConcurrencyIT {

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
    void seatsConfirmedWhileTheConfirmCallIsInFlight() throws Exception {
        h.voidAllTickets();
        UUID id = h.confirming("hold-inflight", "A1", "A2");
        ConsumerRecord<String, byte[]> event = Events.seatsConfirmed(id, h.versions(id));
        var consumed = new java.util.concurrent.CompletableFuture<Void>();
        h.seat.beforeNextConfirmAnswer(() -> {
            try {
                java.util.concurrent.CompletableFuture.runAsync(() -> h.deliver(event)).get(20, TimeUnit.SECONDS);
                consumed.complete(null);
            } catch (Exception e) {
                consumed.completeExceptionally(e);
            }
        });

        h.runner().runNow(id, CheckoutHarness.shortWait());

        consumed.get(1, TimeUnit.SECONDS); // the consumer committed while the step was still waiting for Seat
        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(h.tickets(id)).isEqualTo(2);
        assertThat(h.count(id, "BookingConfirmed")).isEqualTo(1);
        assertThat(h.count(id, "TicketsIssued")).isEqualTo(1);
        assertThat(h.saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "DONE");
    }

    @Test
    void aSettlementRacingTheUnknownDeadlineGoesOneWay() throws Exception {
        for (int round = 0; round < 15; round++) {
            UUID id = h.paying("hold-race-" + round, "A1", "A2");
            h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));
            h.reservedUntilIn(id, "-15 minutes");
            ConsumerRecord<String, byte[]> settled = Events.settled(id, h.paymentId(id), h.amount(id), false);
            Callable<Object> consume = () -> {
                h.deliver(settled);
                return null;
            };
            Callable<Object> sweep = () -> h.deadlines().tick();

            Sweeps.together(List.of(consume, sweep, consume));

            assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
            if (h.status(id).equals("CONFIRMING_SEATS")) {
                assertThat(h.events(id)).doesNotContain("BookingCompensating");
                assertThat(h.saga(id)).containsEntry("step", "CONFIRM_SEATS");
                h.jdbc.update("UPDATE saga_state SET status = 'DONE' WHERE booking_id = ?", id);
            } else {
                assertThat(h.status(id)).isEqualTo("COMPENSATING");
                assertThat(h.count(id, "BookingCompensating")).isEqualTo(1);
                assertThat(h.count(id, "PaymentResolved")).isEqualTo(1);
                assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS");
            }
            String eventId = new ObjectMapper().readTree(settled.value()).path("eventId").asText();
            assertThat(h.jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id = ?", Integer.class,
                    UUID.fromString(eventId))).isEqualTo(1);
        }
    }
}
