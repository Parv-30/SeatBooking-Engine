package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 X11 and X12: a crash around the confirm still ends in one confirmed booking with one set of tickets. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ConfirmCrashIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static final ObjectMapper JSON = new ObjectMapper();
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

    private static void assertConfirmedOnce(UUID id) {
        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(h.tickets(id)).isEqualTo(2);
        assertThat(h.events(id).stream().filter("BookingConfirmed"::equals)).hasSize(1);
        assertThat(h.events(id).stream().filter("TicketsIssued"::equals)).hasSize(1);
        assertThat(h.events(id)).doesNotContain("BookingCompensating", "PaymentResolved");
        assertThat(h.saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "DONE");
    }

    @Test
    void beforeCall() throws Exception {
        UUID id = h.confirming("hold-before-call", "A1", "A2");
        // the process dies here: B6 committed, Seat has not been asked, there are no tickets
        assertThat(h.seat.confirmCalls(id)).isEmpty();
        assertThat(h.tickets(id)).isZero();
        assertThat(h.saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "ACTIVE");

        h.sweepUntilQuiet(3); // the restarted service

        assertThat(h.seat.confirmCalls(id)).hasSize(1);
        JsonNode versions = h.seat.confirmCalls(id).get(0).body().path("ownershipVersions");
        assertThat(versions.size()).as("every stored version").isEqualTo(2);
        h.versions(id).forEach((seat, v) -> assertThat(versions.path(seat).asLong()).isEqualTo(v));
        assertConfirmedOnce(id);
    }

    @Test
    void afterSeatCommit() throws Exception {
        UUID id = h.confirming("hold-after-commit", "A1", "A2");
        h.seat.commitButDropNextConfirmReply();

        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.seat.isConfirmed(id)).as("Seat committed").isTrue();
        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.events(id)).doesNotContain("BookingCompensating");

        h.makeDue(id);
        h.runner().runNow(id, CheckoutHarness.shortWait()); // replay: alreadyConfirmed
        h.deliver(Events.seatsConfirmed(id, h.versions(id))); // and Seat's own event arrives too

        assertThat(h.seat.confirmCalls(id)).hasSize(2);
        assertConfirmedOnce(id);
    }

    @Test
    void seatsConfirmedFirstMakesTheStepANoOp() throws Exception {
        UUID id = h.confirming("hold-event-first", "A1", "A2");
        ConsumerRecord<String, byte[]> event = Events.seatsConfirmed(id, h.versions(id));

        h.deliver(event);
        h.deliver(event); // a duplicate
        h.sweepUntilQuiet(3);

        assertThat(h.seat.confirmCalls(id)).isEmpty();
        assertConfirmedOnce(id);
    }

    @Test
    void aDuplicatePaymentSettledProducesOneConfirm() throws Exception {
        UUID id = h.paying("hold-dup-settled", "A1", "A2");
        ConsumerRecord<String, byte[]> event = Events.settled(id, h.paymentId(id), h.amount(id), false);

        double stale = staleSettlements();
        h.deliver(event);
        h.deliver(event);
        // the redelivery stopped at the inbox: it never reached the booking grid, which would also have absorbed it
        assertThat(staleSettlements()).isEqualTo(stale);
        assertThat(h.jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id = ?", Integer.class,
                java.util.UUID.fromString(eventId(event)))).isEqualTo(1);
        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false)); // the same fact under a new eventId
        h.sweepUntilQuiet(3);
        h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false)); // and after the confirm
        h.sweepUntilQuiet(3);

        assertThat(h.seat.confirmCalls(id)).hasSize(1);
        assertConfirmedOnce(id);
    }

    private static double staleSettlements() {
        return h.app.getBean(io.micrometer.core.instrument.MeterRegistry.class).find("booking_stale_triggers_total")
                .tag("trigger", "SETTLED_MATCH").counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private static String eventId(ConsumerRecord<String, byte[]> record) {
        try {
            return JSON.readTree(record.value()).path("eventId").asText();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A consumed event's id is the causation id of what it causes. */
    @Test
    void whatAnEventCausesNamesItAsItsCause() throws Exception {
        UUID id = h.confirming("hold-causation", "A1", "A2");
        ConsumerRecord<String, byte[]> event = Events.seatsConfirmed(id, h.versions(id));

        h.deliver(event);

        assertThat(h.jdbc.queryForList("SELECT body->>'causationId' FROM outbox WHERE aggregate_id = ? "
                + "AND body->>'type' IN ('BookingConfirmed', 'TicketsIssued')", String.class, id.toString()))
                .containsExactly(eventId(event), eventId(event));
        h.voidAllTickets();
    }

    /** A SeatsConfirmed that names every stored version but not every seat of the booking confirms nothing. */
    @Test
    void aConfirmationOfOnlyPartOfTheSeatsConfirmsNothing() throws Exception {
        UUID id = h.confirming("hold-part", "A1", "A2");
        h.jdbc.update("UPDATE booking_seat SET ownership_version = NULL WHERE booking_id = ? AND seat_id = 'A2'", id);
        ConsumerRecord<String, byte[]> event = Events.seatsConfirmed(id, h.versions(id));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.deliver(event))
                .isInstanceOf(dev.seatflow.platform.inbox.ImpossibleEventException.class);

        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");
        assertThat(h.tickets(id)).isZero();
    }

    /** Carried item (e): ids in TicketsIssued, and no ticket token in any event or log line. */
    @Test
    void noTicketTokenReachesAnEventOrTheLog(CapturedOutput output) throws Exception {
        UUID id = h.confirming("hold-tokens", "A1", "A2");
        h.sweepUntilQuiet(3);
        assertConfirmedOnce(id);

        BookingStack.Reply reply = BookingStack.call(h.app, "GET", "/v1/bookings/" + id + "/tickets",
                BookingStack.token(CheckoutHarness.USER, "customer"), null, null);
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        List<String> ticketIds = new ArrayList<>();
        List<String> secrets = new ArrayList<>();
        for (JsonNode ticket : JSON.readTree(reply.body())) {
            ticketIds.add(ticket.path("ticketId").asText());
            secrets.add(ticket.path("token").asText());
            secrets.add(ticket.path("token").asText().split("\\.")[3]);
        }
        assertThat(secrets).hasSize(4).allSatisfy(s -> assertThat(s).isNotBlank());

        JsonNode issued = h.payload(id, "TicketsIssued");
        assertThat(issued.fieldNames()).toIterable().containsExactlyInAnyOrder("bookingId", "showId", "ticketIds");
        List<String> published = new ArrayList<>();
        issued.path("ticketIds").forEach(n -> published.add(n.asText()));
        assertThat(published).containsExactlyInAnyOrderElementsOf(ticketIds);
        List<String> bodies = h.jdbc.queryForList("SELECT body::text FROM outbox", String.class);
        assertThat(bodies).isNotEmpty();
        for (String secret : secrets) {
            assertThat(bodies).noneSatisfy(body -> assertThat(body).contains(secret));
            assertThat(output.getAll()).doesNotContain(secret);
        }
        assertThat(h.payload(id, "BookingConfirmed").path("paymentId").asText()).isEqualTo(h.paymentId(id).toString());
        assertThat(h.payload(id, "BookingConfirmed").path("amountPaise").asLong()).isEqualTo(h.amount(id));
    }

    /** Carried item (i): what a sweep writes carries the booking's own correlation and trace ids. */
    @Test
    void eventsWrittenBySweepsCarryTheBookingsIds() throws Exception {
        UUID id = h.confirming("hold-correlation", "A1", "A2");
        Map<String, Object> booking = h.booking(id);

        h.sweepUntilQuiet(3);

        List<Map<String, Object>> events = h.jdbc.queryForList("SELECT body->>'correlationId' AS c, body->>'traceId' AS t "
                + "FROM outbox WHERE aggregate_id = ? AND body->>'type' IN ('BookingConfirmed', 'TicketsIssued')",
                id.toString());
        assertThat(events).hasSize(2).allSatisfy(e -> assertThat(e)
                .containsEntry("c", booking.get("correlation_id")).containsEntry("t", booking.get("trace_id")));
    }
}
