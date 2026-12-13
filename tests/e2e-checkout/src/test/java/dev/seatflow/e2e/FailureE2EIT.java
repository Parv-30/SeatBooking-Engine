package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The failures of RFC 0002 section 12 that need the whole stack: Seat database errors, Redis down, a lost
 * reservation, and Booking killed at the three points where it has told Seat to do something and not yet recorded it.
 * A crash point is held open by a row or table lock taken from the test, so no kill depends on timing luck.
 */
class FailureE2EIT {

    private static final Stack STACK = Stack.get();

    /** Whatever a failed case left stopped or revoked is put back, so the next case starts from a whole stack. */
    @AfterEach
    void restore() {
        STACK.sql("GRANT SELECT ON seat.seat_booking TO seat_app");
        STACK.compose("start", "redis", "booking", "ledger-service");
        STACK.awaitReady("BOOKING_HOST_PORT", "/actuator/health/readiness");
        STACK.awaitReady("SEAT_HOST_PORT", "/readyz");
        STACK.awaitReady("RECONCILE_LEDGER_HOST_PORT", "/actuator/health");
    }

    /** F2, FreshReserveAfterDbBlipIT: Seat's database fails before commit, the hold is kept and the retry reserves. */
    @Test
    void freshReserveAfterDbBlip() {
        String customer = customer("e2e-db-blip");
        Stack.Hold hold = STACK.hold(customer, "e2e-db-blip", List.of("A1", "A2"));
        STACK.sql("REVOKE SELECT ON seat.seat_booking FROM seat_app");

        String bookingId = STACK.book(customer, hold);
        Stack.pause(Duration.ofSeconds(3));
        assertThat(STACK.booking(customer, bookingId).text("status")).isEqualTo("RESERVING_SEATS");

        STACK.sql("GRANT SELECT ON seat.seat_booking TO seat_app");
        STACK.await(customer, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(90));
        assertThat(STACK.seatRows(bookingId)).hasSize(2);
        STACK.pay(customer, bookingId, Stack.CARD_OK);
        STACK.await(customer, bookingId, "CONFIRMED", Duration.ofSeconds(60));
    }

    /** F14, FlagLeadIT.sweeperDoesNotExpireInFlight: the flag keeps Seat's sweeper off a payment in flight. */
    @Test
    void sweeperDoesNotExpireInFlight() {
        String customer = customer("e2e-flag-lead");
        String bookingId = reserved(customer, "e2e-flag-lead", "A1");
        // the control: a reservation of the same show with no payment, so no flag, falling due at the same moment
        String unflagged = reserved(STACK.customerToken("customer2"), "e2e-flag-lead", "A2");
        STACK.compose("stop", "ledger-service"); // the payment is requested and stays without an outcome
        STACK.pay(customer, bookingId, Stack.CARD_OK);

        // the end of the reservation is brought forward: inside the 45 s flag lead now
        STACK.sql("UPDATE booking.booking SET reserved_until = now() + interval '40 seconds' "
                + "WHERE booking_id = ?::uuid", bookingId);
        STACK.sql("UPDATE seat.seat_booking SET reserved_until = now() + interval '40 seconds' "
                + "WHERE booking_id IN (?, ?)", bookingId, unflagged);
        STACK.await(customer, bookingId, "PAYMENT_UNKNOWN", Duration.ofSeconds(20));
        Stack.waitFor(Duration.ofSeconds(20), "Seat to record the flag", () -> List.of("t").equals(STACK.column(
                "SELECT payment_unknown FROM seat.booking_hold_flag WHERE booking_id = ?", bookingId)));

        // two sweep periods past the end of the reservation
        Stack.waitFor(Duration.ofSeconds(60), "the reservation to be overdue", () -> List.of("t").equals(STACK.column(
                "SELECT bool_and(reserved_until < now() - interval '11 seconds') FROM seat.seat_booking "
                        + "WHERE booking_id = ?", bookingId)));
        assertThat(STACK.seatRows(unflagged)).as("the sweeper ran: the unflagged reservation is gone").isEmpty();
        assertThat(STACK.seatRows(bookingId)).singleElement().asString().startsWith("A1:PENDING_PAYMENT:");
        assertThat(STACK.holdResponse(STACK.customerToken("customer2"), "e2e-flag-lead", List.of("A1")).status())
                .isEqualTo(409);

        STACK.compose("start", "ledger-service");
        STACK.await(customer, bookingId, "CONFIRMED", Duration.ofMinutes(4));
        assertThat(STACK.seatRows(bookingId)).singleElement().asString().startsWith("A1:CONFIRMED:");
    }

    /** F18, ConfirmLostIT: paid, the reservation is gone at confirm time: 100% back, never CONFIRMED. */
    @Test
    void confirmLost() {
        String customer = customer("e2e-confirm-lost");
        String bookingId = reserved(customer, "e2e-confirm-lost", "A1");
        lose(customer, "e2e-confirm-lost", bookingId, "A1");

        STACK.pay(customer, bookingId, Stack.CARD_OK);
        STACK.await(customer, bookingId, "REFUNDED", Duration.ofSeconds(120));
        Stack.waitFor(Duration.ofSeconds(60), "the refund to settle", () -> "SETTLED".equals(
                STACK.booking(customer, bookingId).body().path("refund").path("status").asText()));
        JsonNode charge = STACK.providerPayment(bookingId);
        assertThat(charge.path("amountRefundedMinor").asLong()).isEqualTo(charge.path("amountMinor").asLong());
        assertThat(STACK.column("SELECT count(*) FROM booking.ticket WHERE booking_id = ?::uuid", bookingId))
                .containsExactly("0");
        STACK.awaitMails(bookingId, 2); // compensating, refunded
    }

    /** F24, RedisDownCheckoutIT: no new reservation without Redis; confirm and release still work. */
    @Test
    void redisDownCheckout() {
        String customer = customer("e2e-redis-down");
        String toCancel = STACK.confirmedBooking(customer, "e2e-redis-down", List.of("A3"));
        String paidDuring = reserved(customer, "e2e-redis-down", "A1");
        String other = STACK.customerToken("customer2");
        Stack.Hold unreserved = STACK.hold(other, "e2e-redis-down", List.of("A2"));
        STACK.compose("stop", "redis");

        String blocked = STACK.book(other, unreserved);
        assertThat(STACK.holdResponse(other, "e2e-redis-down", List.of("A4")).status()).isEqualTo(503);
        STACK.pay(customer, paidDuring, Stack.CARD_OK);
        STACK.await(customer, paidDuring, "CONFIRMED", Duration.ofSeconds(90));
        cancel(customer, toCancel);
        STACK.await(customer, toCancel, "CANCELLED", Duration.ofSeconds(90));
        assertThat(STACK.seatRows(toCancel)).isEmpty();
        assertThat(STACK.booking(other, blocked).text("status")).isEqualTo("RESERVING_SEATS");

        STACK.compose("start", "redis");
        // the restart starts a new fencing generation: the old hold cannot become a reservation
        STACK.await(other, blocked, "FAILED_SEATS_UNAVAILABLE", Duration.ofSeconds(120));
        assertThat(STACK.seatRows(blocked)).isEmpty();
        Stack.waitFor(Duration.ofSeconds(60), "holds to work again", () -> STACK
                .holdResponse(other, "e2e-redis-down", List.of("A2")).status() == 201);
        assertThat(STACK.holdResponse(STACK.customerToken("customer1"), "e2e-redis-down", List.of("A1")).status())
                .as("the seat confirmed while Redis was down stays owned").isEqualTo(409);
        Stack.waitFor(Duration.ofSeconds(60), "the cancel refund to settle", () -> "SETTLED".equals(
                STACK.booking(customer, toCancel).body().path("refund").path("status").asText()));
    }

    /** X2, CheckoutCrashIT.seatCommittedNoReply: Seat committed the reservation, Booking died without recording it. */
    @Test
    void checkoutCrashSeatCommittedNoReply() throws SQLException {
        String show = "e2e-checkout-crash";
        String customer = customer(show);
        Stack.Hold hold = STACK.hold(customer, show, List.of("A1", "A2"));
        CompletableFuture<Stack.Response> create;
        String bookingId;
        List<String> committed;
        try (Connection seatLock = STACK.db(); Connection bookingLock = STACK.db()) {
            // Seat waits on the show row, so the booking row exists and its reserve is in flight
            lock(seatLock, "SELECT 1 FROM seat.show_state WHERE show_id = '" + show + "' FOR UPDATE");
            create = CompletableFuture.supplyAsync(() -> STACK.http("POST", STACK.bookingUrl() + "/v1/bookings",
                    customer, Stack.bookingBody(hold), Map.of("Idempotency-Key", UUID.randomUUID().toString())));
            Stack.waitFor(Duration.ofSeconds(5), "the booking row", () -> !STACK.column(
                    "SELECT booking_id FROM booking.booking WHERE hold_id = ? AND status = 'RESERVING_SEATS'",
                    hold.holdId()).isEmpty());
            bookingId = STACK.column("SELECT booking_id FROM booking.booking WHERE hold_id = ?", hold.holdId())
                    .getFirst();
            // Booking cannot record the answer; then Seat may commit
            lock(bookingLock, "SELECT 1 FROM booking.booking WHERE booking_id = '" + bookingId + "' FOR UPDATE");
            seatLock.rollback();
            Stack.waitFor(Duration.ofSeconds(10), "Seat to commit", () -> STACK.seatRows(bookingId(hold)).size() == 2);
            committed = STACK.seatRows(bookingId);
            STACK.kill("booking");
            bookingLock.rollback();
        }
        create.exceptionally(gone -> null).join();
        assertThat(STACK.column("SELECT status FROM booking.booking WHERE booking_id = ?::uuid", bookingId))
                .containsExactly("RESERVING_SEATS");

        STACK.startBooking();
        STACK.await(customer, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(120));
        assertThat(STACK.seatRows(bookingId)).as("the same reservation, not a second one").isEqualTo(committed);
        STACK.pay(customer, bookingId, Stack.CARD_OK);
        STACK.await(customer, bookingId, "CONFIRMED", Duration.ofSeconds(60));
    }

    /** X12, ConfirmCrashIT.afterSeatCommit: Seat confirmed, Booking died before tickets were written. */
    @Test
    void confirmCrashAfterSeatCommit() throws SQLException {
        String show = "e2e-confirm-crash";
        String customer = customer(show);
        String bookingId = reserved(customer, show, "A1");
        try (Connection tickets = STACK.db()) {
            lock(tickets, "LOCK TABLE booking.ticket IN EXCLUSIVE MODE");
            STACK.pay(customer, bookingId, Stack.CARD_OK);
            Stack.waitFor(Duration.ofSeconds(60), "Seat to confirm", () -> STACK.seatRows(bookingId).stream()
                    .anyMatch(r -> r.contains(":CONFIRMED:")));
            STACK.kill("booking");
            tickets.rollback();
        }
        assertThat(STACK.column("SELECT status FROM booking.booking WHERE booking_id = ?::uuid", bookingId))
                .containsExactly("CONFIRMING_SEATS");

        STACK.startBooking();
        STACK.await(customer, bookingId, "CONFIRMED", Duration.ofSeconds(120));
        assertThat(STACK.column("SELECT count(*) FROM booking.ticket WHERE booking_id = ?::uuid", bookingId))
                .containsExactly("1");
        STACK.awaitMails(bookingId, 1);
    }

    /** X15, CancelCrashIT.afterRelease: the seats are free, Booking died before recording CANCELLED. */
    @Test
    void cancelCrashAfterRelease() throws SQLException {
        String show = "e2e-cancel-crash";
        String customer = customer(show);
        String bookingId = STACK.confirmedBooking(customer, show, List.of("A1"));
        try (Connection seats = STACK.db(); Connection row = STACK.db()) {
            lock(seats, "SELECT 1 FROM seat.seat_booking WHERE booking_id = '" + bookingId + "' FOR UPDATE");
            CompletableFuture<Void> cancelled = CompletableFuture.runAsync(() -> cancel(customer, bookingId));
            Stack.waitFor(Duration.ofSeconds(10), "the cancel decision", () -> List.of("CANCELLATION_PENDING")
                    .equals(STACK.column("SELECT status FROM booking.booking WHERE booking_id = ?::uuid", bookingId)));
            lock(row, "SELECT 1 FROM booking.booking WHERE booking_id = '" + bookingId + "' FOR UPDATE");
            seats.rollback();
            Stack.waitFor(Duration.ofSeconds(60), "the seats to be released", () -> STACK.seatRows(bookingId).isEmpty());
            STACK.kill("booking");
            row.rollback();
            cancelled.exceptionally(gone -> null).join();
        }
        assertThat(STACK.column("SELECT status FROM booking.booking WHERE booking_id = ?::uuid", bookingId))
                .containsExactly("CANCELLATION_PENDING");
        String other = STACK.customerToken("customer2");
        assertThat(STACK.holdResponse(other, show, List.of("A1")).status()).as("freed before CANCELLED").isEqualTo(201);

        STACK.startBooking();
        STACK.await(customer, bookingId, "CANCELLED", Duration.ofSeconds(120));
        Stack.waitFor(Duration.ofSeconds(90), "the refund to settle", () -> "SETTLED".equals(
                STACK.booking(customer, bookingId).body().path("refund").path("status").asText()));
        assertThat(STACK.providerPayment(bookingId).path("amountRefundedMinor").asLong()).isEqualTo(22_500);
    }

    /**
     * The reservation vanishes on both sides, with no event: Seat never deletes a row and keeps its Redis keys, so
     * removing the row alone would leave a state that cannot occur (and that reconcile rightly reports).
     */
    private static void lose(String customer, String show, String bookingId, String seat) {
        String holdId = STACK.column("SELECT hold_id FROM booking.booking WHERE booking_id = ?::uuid", bookingId)
                .getFirst();
        STACK.sql("DELETE FROM seat.seat_booking WHERE booking_id = ?", bookingId);
        String keys = "{" + show + "}:";
        // the password stays inside the container: never in the arguments, which failure messages print
        String deleted = STACK.compose("exec", "-T", "redis", "sh", "-c",
                "REDISCLI_AUTH=$REDIS_PASSWORD exec redis-cli DEL $0 $@",
                "hold:" + keys + seat, "uhold:" + keys + Stack.subject(customer), "holdrec:" + keys + holdId);
        assertThat(deleted.strip()).as("the reservation's three keys").isEqualTo("3");
    }

    private static String bookingId(Stack.Hold hold) {
        return STACK.column("SELECT booking_id FROM booking.booking WHERE hold_id = ?", hold.holdId()).getFirst();
    }

    private static void cancel(String customer, String bookingId) {
        Stack.Response response = STACK.http("POST", STACK.bookingUrl() + "/v1/bookings/" + bookingId + "/cancel",
                customer, Map.of("expectedRefundPaise", 22_500),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(response.status()).as("cancel: %s", response).isEqualTo(202);
    }

    private static void lock(Connection connection, String sql) throws SQLException {
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String customer(String show) {
        STACK.seedShow(show, 40);
        return STACK.customerToken("customer1");
    }

    private static String reserved(String customer, String show, String seat) {
        String bookingId = STACK.book(customer, STACK.hold(customer, show, List.of(seat)));
        STACK.await(customer, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(30));
        return bookingId;
    }
}
