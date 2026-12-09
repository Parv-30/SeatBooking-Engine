package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F1 (and F2): a transient Seat failure keeps the booking in RESERVING_SEATS and the retry succeeds. */
@Testcontainers
class ReserveTransientIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES, "--seat.read-timeout=400ms");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    private static final Duration BUDGET = Duration.ofSeconds(3);

    @Test
    void eachCode() throws Exception {
        record Case(String name, Runnable script) {
        }
        List<Case> cases = List.of(
                new Case("GENERATION_RECOVERING", () -> h.seat.queueReserve("reserve-generation-recovering")),
                new Case("REDIS_UNAVAILABLE", () -> h.seat.queueReserve("reserve-redis-unavailable")),
                new Case("DB_UNAVAILABLE", () -> h.seat.queueReserve("reserve-db-unavailable")),
                new Case("RESERVE_IN_PROGRESS", () -> h.seat.queueReserve("reserve-in-progress")),
                new Case("timeout", () -> h.seat.delayNextReserve(Duration.ofSeconds(1))),
                new Case("500", () -> h.seat.queueReserve("reserve-internal")));
        for (Case c : cases) {
            String hold = "hold-" + UUID.randomUUID().toString().substring(0, 8);
            UUID id = h.create(hold, "A1", "A2");
            int before = h.seat.reserveCalls().size();
            c.script().run();

            h.runner().runNow(id, BUDGET);

            assertThat(h.status(id)).as(c.name()).isEqualTo("RESERVING_SEATS");
            assertThat(h.saga(id)).as(c.name()).containsEntry("status", "ACTIVE").containsEntry("retry_count", 1);
            assertThat(h.saga(id).get("last_error_code")).as(c.name()).isNotNull();
            assertThat(h.versions(id)).as("nothing recorded from a failed attempt").isEmpty();
            assertThat(h.events(id)).containsExactly("BookingCreated");

            h.makeDue(id);
            h.runner().runNow(id, BUDGET);

            assertThat(h.status(id)).as(c.name()).isEqualTo("AWAITING_PAYMENT");
            assertThat(h.saga(id)).containsEntry("status", "DONE").containsEntry("last_ok_step", "RESERVE_SEATS");
            assertThat(h.versions(id)).containsOnlyKeys("A1", "A2");
            assertThat(h.events(id)).containsExactly("BookingCreated", "BookingAwaitingPayment");
            var calls = h.seat.reserveCalls().subList(before, h.seat.reserveCalls().size());
            assertThat(calls).as(c.name() + ": retried with the same body, same hold, same deadline").hasSize(2);
            assertThat(calls.get(1).body()).isEqualTo(calls.get(0).body());
            assertThat(calls.get(0).body().path("holdId").asText()).isEqualTo(hold);
            assertThat(calls.get(0).body().fieldNames()).toIterable().containsExactlyInAnyOrder("bookingId", "showId",
                    "holdId", "userId", "showVersion", "fencing", "deadline");
            assertThat(calls.get(0).authorization()).startsWith("Bearer ");
            Map<String, Object> row = h.booking(id);
            Instant reservedUntil = ((java.sql.Timestamp) row.get("reserved_until")).toInstant();
            Instant payBy = ((java.sql.Timestamp) row.get("pay_by")).toInstant();
            assertThat(payBy).isEqualTo(reservedUntil.minusSeconds(60));
        }
    }

    @Test
    void anExpiredServiceTokenIsRefreshedAndTheStepRetried() throws Exception {
        UUID id = h.create("hold-401", "A1");
        int tokens = h.payment.tokenCalls();
        h.seat.unauthorizedNext(1);

        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("RESERVING_SEATS");
        assertThat(h.saga(id)).containsEntry("last_error_code", "UNAUTHORIZED");
        h.makeDue(id);
        h.runner().runNow(id, BUDGET);
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.payment.tokenCalls()).as("the 401 made the client fetch a new token").isGreaterThan(tokens);
    }

    @Test
    void theDeadlinePassingDuringRetriesFailsTheBookingWithoutAnotherCall() throws Exception {
        UUID id = h.create("hold-deadline", "A1");
        h.jdbc.update("UPDATE booking SET card_token = 'tok_test_1' WHERE booking_id = ?", id);
        h.seat.queueReserve("reserve-generation-recovering");
        h.runner().runNow(id, BUDGET);
        assertThat(h.status(id)).isEqualTo("RESERVING_SEATS");
        int calls = h.seat.reserveCalls().size();

        h.jdbc.update("UPDATE booking SET reserve_deadline = now() - interval '1 second' WHERE booking_id = ?", id);
        h.makeDue(id);
        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.booking(id)).containsEntry("status_reason", "RESERVE_DEADLINE").containsEntry("card_token", null);
        assertThat(h.seat.reserveCalls()).as("no call after the deadline").hasSize(calls);
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingFailed");
        assertThat(h.saga(id)).containsEntry("status", "DONE");
    }

    @Test
    void aRetryDoesNotFailTheBookingWhileTheDeadlineIsAhead() throws Exception {
        UUID id = h.create("hold-ahead", "A1");
        h.seat.queueReserve("reserve-generation-recovering", "reserve-generation-recovering");
        h.runner().runNow(id, BUDGET);
        h.makeDue(id);
        h.runner().runNow(id, BUDGET);
        assertThat(h.status(id)).isEqualTo("RESERVING_SEATS");
        assertThat(h.saga(id)).containsEntry("retry_count", 2);
        // the back-off grows: 500 ms, then 1 s (each +-25%)
        h.makeDue(id);
        h.runner().runNow(id, BUDGET);
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
    }
}
