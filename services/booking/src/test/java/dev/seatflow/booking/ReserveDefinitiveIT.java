package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F3, F4: a definitive Seat answer fails the booking (B4); seats Booking knows about are released. */
@Testcontainers
class ReserveDefinitiveIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;
    private static final Duration BUDGET = Duration.ofSeconds(3);

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES);
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    private UUID bookingWithToken(String hold, String... seats) throws Exception {
        UUID id = h.create(hold, seats);
        h.jdbc.update("UPDATE booking SET card_token = 'tok_test_1' WHERE booking_id = ?", id);
        return id;
    }

    @Test
    void eachCode() throws Exception {
        Map<String, String> fixtureToCode = new java.util.LinkedHashMap<>();
        fixtureToCode.put("reserve-seat-conflict", "SEAT_CONFLICT");
        fixtureToCode.put("reserve-hold-invalid", "HOLD_INVALID");
        fixtureToCode.put("reserve-version-mismatch", "SHOW_VERSION_MISMATCH");
        fixtureToCode.put("reserve-not-bookable", "SHOW_NOT_BOOKABLE");
        fixtureToCode.put("reserve-expired", "RESERVATION_EXPIRED");
        fixtureToCode.put("reserve-show-not-found", "SHOW_NOT_FOUND");
        for (var entry : fixtureToCode.entrySet()) {
            UUID id = bookingWithToken("hold-" + entry.getValue().toLowerCase().replace('_', '-'), "A1", "A2");
            int releases = h.seat.releaseCalls().size();
            h.seat.queueReserve(entry.getKey());

            h.runner().runNow(id, BUDGET);

            String name = entry.getKey();
            assertThat(h.status(id)).as(name).isEqualTo("FAILED_SEATS_UNAVAILABLE");
            assertThat(h.booking(id)).as(name).containsEntry("status_reason", entry.getValue())
                    .containsEntry("card_token", null);
            assertThat(h.events(id)).as(name).containsExactly("BookingCreated", "BookingFailed");
            assertThat(h.saga(id)).as(name).containsEntry("status", "DONE");
            assertThat(h.seat.releaseCalls()).as(name + ": Seat holds nothing for it").hasSize(releases);
            assertThat(h.versions(id)).isEmpty();
            // definitive: the sweep does not call Seat again
            h.sweepUntilQuiet(2);
            assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("bookingId").asText().equals(id.toString())))
                    .as(name + ": one call").hasSize(1);
        }
    }

    @Test
    void aCallSeatRefusesAsMalformedIsAContractBugNotARetry() throws Exception {
        UUID id = bookingWithToken("hold-contract", "A1");
        double alerts = h.app.getBean(MeterRegistry.class).counter("booking_alerts_total", "type", "seat_contract_bug").count();
        h.seat.queueReserve("reserve-booking-conflict");

        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.booking(id)).containsEntry("status_reason", "INTERNAL_CONTRACT").containsEntry("card_token", null);
        assertThat(h.app.getBean(MeterRegistry.class).counter("booking_alerts_total", "type", "seat_contract_bug").count())
                .isEqualTo(alerts + 1);
        assertThat(h.seat.reserveCalls().stream().filter(c -> c.body().path("holdId").asText().equals("hold-contract")))
                .hasSize(1);
    }

    @Test
    void holdLostAfterDbError() throws Exception {
        // RFC 0001 amendment 1: the first attempt fails before commit and the hold could not be restored
        UUID id = bookingWithToken("hold-lost", "A1", "A2");
        h.seat.queueReserve("reserve-db-unavailable", "reserve-hold-invalid");

        h.runner().runNow(id, BUDGET);
        assertThat(h.status(id)).as("a transient error does not fail the booking").isEqualTo("RESERVING_SEATS");
        h.makeDue(id);
        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.booking(id)).containsEntry("status_reason", "HOLD_INVALID").containsEntry("card_token", null);
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingFailed");
    }

    @Test
    void tooLittleTimeLeftFailsTheBookingAndReleasesOnce() throws Exception {
        UUID id = bookingWithToken("hold-short", "A1", "A2");
        h.seat.reservedUntilIn(Duration.ofSeconds(50)); // under the 60 s pay margin
        try {
            h.runner().runNow(id, BUDGET);
        } finally {
            h.seat.reservedUntilIn(Duration.ofMinutes(10));
        }

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.booking(id)).containsEntry("status_reason", "RESERVATION_TOO_SHORT").containsEntry("card_token", null);
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingFailed");
        var releases = h.seat.releaseCalls().stream()
                .filter(c -> c.path().endsWith(id.toString())).toList();
        assertThat(releases).as("one release, with the versions Seat gave and the reason").hasSize(1);
        assertThat(releases.get(0).body().path("reason").asText()).isEqualTo("RESERVE_FAILED");
        assertThat(releases.get(0).body().path("ownershipVersions").size()).isEqualTo(2);
        assertThat(h.seat.rows(id)).as("the seats are free again").isEmpty();
        assertThat(h.saga(id)).containsEntry("status", "DONE").containsEntry("step", "RELEASE_SEATS");
        h.sweepUntilQuiet(2);
        assertThat(h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString()))).hasSize(1);
    }

    @Test
    void anotherSeatSetFailsTheBookingAndReleasesEverySeatSeatReserved() throws Exception {
        UUID id = bookingWithToken("hold-set", "A1");
        h.seat.seatsForHold("hold-set", "A1", "A2"); // Seat answers with a seat the booking never asked for

        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.booking(id)).containsEntry("status_reason", "SEAT_SET_MISMATCH").containsEntry("card_token", null);
        var release = h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString())).toList();
        assertThat(release).as("one release, naming every seat Seat reserved (it refuses a partial one)").hasSize(1);
        assertThat(release.get(0).body().path("ownershipVersions").size()).isEqualTo(2);
        assertThat(release.get(0).body().path("reason").asText()).isEqualTo("RESERVE_FAILED");
        assertThat(h.seat.rows(id)).as("nothing is left held").isEmpty();
        assertThat(h.saga(id)).containsEntry("status", "DONE").containsEntry("step", "RESERVE_SEATS");
    }

    @Test
    void theStubRefusesAPartialReleaseLikeTheRealSeat() throws Exception {
        UUID id = UUID.randomUUID();
        h.seat.putRows(id, Map.of("A1", 7L, "A2", 8L));
        var client = h.app.getBean(dev.seatflow.booking.seat.SeatClient.class);
        assertThat(client.release(id, Map.of("A1", 7L), "RESERVE_FAILED"))
                .isEqualTo(dev.seatflow.booking.seat.ReleaseResult.BUG); // 400 VALIDATION_ERROR
        assertThat(h.seat.rows(id)).hasSize(2);
        assertThat(client.release(id, Map.of("A1", 7L, "A2", 8L), "RESERVE_FAILED"))
                .isEqualTo(dev.seatflow.booking.seat.ReleaseResult.RELEASED);
    }

    @Test
    void lessThanTheSeatMarginBeforeTheDeadlineIsTheDeadlineNotAContractBug() throws Exception {
        UUID id = bookingWithToken("hold-edge", "A1");
        int calls = h.seat.reserveCalls().size();
        h.jdbc.update("UPDATE booking SET reserve_deadline = now() + interval '900 milliseconds' WHERE booking_id = ?", id);

        h.runner().runNow(id, BUDGET);

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        assertThat(h.booking(id)).containsEntry("status_reason", "RESERVE_DEADLINE");
        assertThat(h.seat.reserveCalls()).as("Seat would answer 400: no call").hasSize(calls);
    }

    @Test
    void aReserveThatCompletesAfterTheBookingDiedIsReleased() throws Exception {
        UUID id = bookingWithToken("hold-dead", "A1", "A2");
        h.seat.delayNextReserve(Duration.ofMillis(1200));
        Thread worker = Thread.ofPlatform().start(() -> h.runner().runNow(id, BUDGET));
        long end = System.currentTimeMillis() + 5000;
        while (h.seat.reserveCalls().stream().noneMatch(c -> c.body().path("bookingId").asText().equals(id.toString()))
                && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        // another actor (the reserve-deadline sweep) failed the booking while the call was in flight
        h.jdbc.update("UPDATE booking SET status = 'FAILED_SEATS_UNAVAILABLE', version = version + 1 WHERE booking_id = ?", id);
        worker.join(8000);

        assertThat(h.status(id)).isEqualTo("FAILED_SEATS_UNAVAILABLE");
        var release = h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString())).toList();
        assertThat(release).hasSize(1);
        assertThat(release.get(0).body().path("reason").asText()).isEqualTo("RESERVE_STALE");
        assertThat(h.seat.rows(id)).isEmpty();
        assertThat(h.events(id)).as("no second BookingFailed from the late step").containsExactly("BookingCreated");
    }

    @Test
    void aReserveThatCompletesAfterAnotherWorkerTookB3ReleasesNothing() throws Exception {
        UUID id = bookingWithToken("hold-alive", "A1", "A2");
        h.seat.delayNextReserve(Duration.ofMillis(1200));
        Thread worker = Thread.ofPlatform().start(() -> h.runner().runNow(id, BUDGET));
        long end = System.currentTimeMillis() + 5000;
        while (h.seat.reserveCalls().stream().noneMatch(c -> c.body().path("bookingId").asText().equals(id.toString()))
                && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        // the other worker finished B3 with the same versions Seat answers on a replay (the stub committed before sleeping)
        Map<String, Long> rows = h.seat.rows(id);
        assertThat(rows).as("Seat has committed the rows").hasSize(2);
        rows.forEach((seat, v) -> h.jdbc.update(
                "UPDATE booking_seat SET ownership_version = ? WHERE booking_id = ? AND seat_id = ?", v, id, seat));
        h.jdbc.update("UPDATE booking SET status = 'AWAITING_PAYMENT', version = version + 1, "
                + "reserved_until = now() + interval '9 minutes', pay_by = now() + interval '8 minutes' WHERE booking_id = ?", id);
        worker.join(8000);

        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.versions(id)).as("the stored versions are Seat's").isEqualTo(rows);
        assertThat(h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString()))).isEmpty();
        assertThat(h.seat.rows(id)).isNotEmpty();
    }
}
