package dev.seatflow.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Scenario 3, a service is killed (SIGKILL) in the middle of bookings and restarted (RFC 0002 sections 6 and 12,
 * RFC 0001 section 9): Booking, Payment and Seat, each at the stages CREATING, RESERVING, AWAITING_PAYMENT and
 * CONFIRMING, then each under live traffic. A stage is held open from the test (a row lock Seat's transaction
 * waits on, or the provider frozen with {@code docker pause}), so no kill depends on timing luck.
 *
 * <ul>
 *   <li>C3.1 the recovery sweeps and leases finish every booking: none is left in a transient state;
 *   <li>C3.2 exactly once: one booking per idempotency key, one payment, one provider charge, one ticket per seat,
 *       no saga event published twice;
 *   <li>C3.3 no seat sold twice, no seat leaked by a booking that failed;
 *   <li>C3.4 a booking whose payment settled while a service was down confirms after the restart;
 *   <li>C3.5 (driver) money reconciles K1-K10 and {@code reconcile} reports no seat discrepancy.
 * </ul>
 */
class CrashChaosIT {

    private static final Chaos C = Chaos.get();
    private static final List<Lock> LOCKS = new ArrayList<>();

    @BeforeAll
    static void seed() {
        for (String tag : List.of("cbook", "cpay", "cseat", "cbrand", "cprand", "csrand")) {
            C.seedShows(tag, 8);
        }
    }

    /** Whatever a failed case left frozen, killed or locked is put back so the next case starts from a whole stack. */
    @AfterEach
    void restore() {
        LOCKS.forEach(Lock::close);
        LOCKS.clear();
        try {
            C.unpause("ledger-service");
        } catch (RuntimeException notPaused) {
            // not paused
        }
        for (String service : List.of("seat", "booking", "payment")) {
            C.up(service);
        }
        C.awaitAllReady();
    }

    // ---- Booking ----

    /** CREATING: twelve creates are in flight when Booking dies; the clients retry with their keys after the restart. */
    @Test
    void bookingKilledDuringCreate() {
        Instant t0 = Instant.now();
        List<Chaos.Hold> holds = new ArrayList<>();
        List<String> users = List.of("customer1", "customer2");
        for (int show = 1; show <= 6; show++) {
            for (String user : users) {
                holds.add(C.hold(C.customerToken(user), Chaos.show("cbook", show), List.of("A" + (users.indexOf(user) + 1))));
            }
        }
        List<CompletableFuture<Chaos.Response>> creates = new ArrayList<>();
        for (int i = 0; i < holds.size(); i++) {
            Chaos.Hold hold = holds.get(i);
            String token = C.customerToken(users.get(i % 2));
            creates.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return C.createBooking(token, hold);
                } catch (UncheckedIOException died) {
                    return new Chaos.Response(0, Chaos.JSON.missingNode(), died.toString());
                }
            }));
        }
        Chaos.pause(Duration.ofMillis(25));
        C.kill("booking");
        long answeredBeforeDeath = creates.stream().map(CompletableFuture::join).filter(r -> r.status() == 201).count();
        Chaos.report("crash/booking-create: " + answeredBeforeDeath + " of " + holds.size()
                + " creates were answered before Booking died, " + C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE 'chaos-cbook-%'")
                + " booking rows exist");
        C.up("booking");

        // the clients retry every create with its key until it is answered
        List<String> bookingIds = new ArrayList<>();
        for (int i = 0; i < holds.size(); i++) {
            Chaos.Hold hold = holds.get(i);
            String token = C.customerToken(users.get(i % 2));
            Chaos.Response[] last = new Chaos.Response[1];
            Chaos.waitFor(Duration.ofSeconds(120), () -> "create of " + hold.holdId() + " answered, last " + last[0], () -> {
                try {
                    last[0] = C.createBooking(token, hold);
                } catch (UncheckedIOException down) {
                    return false;
                }
                return last[0].status() == 200 || last[0].status() == 201;
            });
            bookingIds.add(last[0].text("bookingId"));
        }
        for (int i = 0; i < holds.size(); i++) {
            assertThat(C.count("SELECT count(*) FROM booking.booking WHERE hold_id = ?", holds.get(i).holdId()))
                    .as("bookings for hold %s (one key, one booking)", holds.get(i).holdId()).isEqualTo(1);
        }
        for (int i = 0; i < bookingIds.size(); i++) {
            String token = C.customerToken(users.get(i % 2));
            C.await(token, bookingIds.get(i), "AWAITING_PAYMENT", Duration.ofSeconds(120));
            C.pay(token, bookingIds.get(i));
        }
        for (int i = 0; i < bookingIds.size(); i++) {
            C.await(C.customerToken(users.get(i % 2)), bookingIds.get(i), "CONFIRMED", Duration.ofSeconds(120));
        }
        exactlyOnce(bookingIds);
        settled("cbook");
        Chaos.report("crash/booking-create: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    /** RESERVING: Seat is blocked mid-reserve when Booking dies; the restart finishes the reservation exactly once. */
    @Test
    void bookingKilledWhileReserving() {
        Instant t0 = Instant.now();
        String show = Chaos.show("cbook", 7);
        String token = C.customerToken("customer1");
        Chaos.Hold hold = C.hold(token, show, List.of("A1", "A2"));
        Lock lock = lock("SELECT 1 FROM seat.show_state WHERE show_id = '" + show + "' FOR UPDATE");
        String bookingId = C.book(token, hold);
        Chaos.waitFor(Duration.ofSeconds(30), "the booking to be RESERVING_SEATS", () -> "RESERVING_SEATS".equals(C.dbStatus(bookingId)));
        Chaos.pause(Duration.ofSeconds(2)); // the saga has called Seat, which waits on the lock
        C.kill("booking");
        lock.close();
        Chaos.pause(Duration.ofSeconds(3)); // Seat finishes the reservation while Booking is dead
        C.up("booking");
        C.await(token, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(120));
        assertThat(C.seatRows(bookingId)).hasSize(2).allMatch(r -> r.contains(":PENDING_PAYMENT:"));
        assertThat(C.createBooking(token, hold).text("bookingId")).as("the retry of the same create").isEqualTo(bookingId);
        C.pay(token, bookingId);
        C.await(token, bookingId, "CONFIRMED", Duration.ofSeconds(120));
        exactlyOnce(List.of(bookingId));
        settled("cbook");
        Chaos.report("crash/booking-reserving: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    /** AWAITING_PAYMENT: the payment settles while Booking is dead; the event is consumed after the restart. */
    @Test
    void bookingKilledWhilePaymentSettles() {
        Instant t0 = Instant.now();
        String token = C.customerToken("customer2");
        String bookingId = C.reserved(token, Chaos.show("cbook", 8), List.of("A1"));
        C.pause("ledger-service"); // the charge is in flight
        C.pay(token, bookingId);
        Chaos.waitFor(Duration.ofSeconds(60), "the payment to exist",
                () -> C.count("SELECT count(*) FROM payment.payment WHERE booking_id = ?::uuid", bookingId) == 1);
        C.kill("booking");
        C.unpause("ledger-service");
        Chaos.waitFor(Duration.ofSeconds(180), "the payment to settle while Booking is down", () -> "SETTLED".equals(
                C.one("SELECT status FROM payment.payment WHERE booking_id = ?::uuid", bookingId)));
        assertThat(C.dbStatus(bookingId)).as("Booking could not have moved").isNotEqualTo("CONFIRMED");
        Chaos.report("crash/booking-settled-while-down: payment SETTLED, booking " + C.dbStatus(bookingId));
        C.up("booking");
        C.await(token, bookingId, "CONFIRMED", Duration.ofSeconds(180));
        exactlyOnce(List.of(bookingId));
        settled("cbook");
        Chaos.report("crash/booking-settled-while-down: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    /** CONFIRMING: Seat's confirm waits on a row lock when Booking dies; the restart re-drives the idempotent confirm. */
    @Test
    void bookingKilledWhileConfirming() {
        Instant t0 = Instant.now();
        String token = C.customerToken("customer1");
        String show = Chaos.show("cbook", 8);
        String bookingId = C.reserved(token, show, List.of("A2", "A3"));
        Lock lock = lock("SELECT 1 FROM seat.seat_booking WHERE booking_id = '" + bookingId + "' FOR UPDATE");
        C.pay(token, bookingId);
        Chaos.waitFor(Duration.ofSeconds(120), "the booking to be CONFIRMING_SEATS", () -> "CONFIRMING_SEATS".equals(C.dbStatus(bookingId)));
        Chaos.pause(Duration.ofSeconds(2));
        C.kill("booking");
        lock.close();
        Chaos.pause(Duration.ofSeconds(2));
        C.up("booking");
        C.await(token, bookingId, "CONFIRMED", Duration.ofSeconds(180));
        assertThat(C.seatRows(bookingId)).hasSize(2).allMatch(r -> r.contains(":CONFIRMED:"));
        exactlyOnce(List.of(bookingId));
        settled("cbook");
        Chaos.report("crash/booking-confirming: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    // ---- Payment ----

    /** The charge is in flight at the provider when Payment dies; the restart retries with the same key: one charge. */
    @Test
    void paymentKilledMidCharge() {
        Instant t0 = Instant.now();
        String token = C.customerToken("customer1");
        String bookingId = C.reserved(token, Chaos.show("cpay", 1), List.of("A1"));
        C.pause("ledger-service");
        C.pay(token, bookingId);
        Chaos.waitFor(Duration.ofSeconds(60), "the payment to exist",
                () -> C.count("SELECT count(*) FROM payment.payment WHERE booking_id = ?::uuid", bookingId) == 1);
        Chaos.pause(Duration.ofSeconds(4)); // the charge request is hung at the frozen provider
        C.kill("payment");
        C.unpause("ledger-service"); // the provider now handles the hung request: money may be taken, nobody is listening
        Chaos.pause(Duration.ofSeconds(8));
        C.up("payment");
        C.await(token, bookingId, "CONFIRMED", Duration.ofSeconds(240));
        assertThat(providerCharges(bookingId)).as("charges at the provider for the booking").isEqualTo(1);
        exactlyOnce(List.of(bookingId));
        settled("cpay");
        Chaos.report("crash/payment-mid-charge: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    /** Payment is down when the customer pays: Booking keeps retrying the create, the restart takes it. */
    @Test
    void paymentDownWhilePaying() {
        Instant t0 = Instant.now();
        String token = C.customerToken("customer2");
        String bookingId = C.reserved(token, Chaos.show("cpay", 2), List.of("A1"));
        C.kill("payment");
        C.pay(token, bookingId); // 202: the token is stored until Payment accepts the create
        Chaos.pause(Duration.ofSeconds(8));
        assertThat(C.dbStatus(bookingId)).isEqualTo("AWAITING_PAYMENT");
        C.up("payment");
        C.await(token, bookingId, "CONFIRMED", Duration.ofSeconds(240));
        assertThat(providerCharges(bookingId)).isEqualTo(1);
        exactlyOnce(List.of(bookingId));
        settled("cpay");
        Chaos.report("crash/payment-down-while-paying: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    // ---- Seat ----

    /** RESERVING: Seat dies mid-reserve; the booking ends definitely (reserved or failed), never stuck, nothing leaks. */
    @Test
    void seatKilledWhileReserving() {
        Instant t0 = Instant.now();
        String show = Chaos.show("cseat", 1);
        String token = C.customerToken("customer1");
        Chaos.Hold hold = C.hold(token, show, List.of("A1"));
        Lock lock = lock("SELECT 1 FROM seat.show_state WHERE show_id = '" + show + "' FOR UPDATE");
        String bookingId = C.book(token, hold);
        Chaos.waitFor(Duration.ofSeconds(30), "RESERVING_SEATS", () -> "RESERVING_SEATS".equals(C.dbStatus(bookingId)));
        Chaos.pause(Duration.ofSeconds(2));
        C.kill("seat");
        lock.close();
        Chaos.pause(Duration.ofSeconds(3));
        C.up("seat");
        String end = endOf(token, bookingId, Duration.ofSeconds(180), "AWAITING_PAYMENT");
        Chaos.report("crash/seat-reserving: the booking ended " + end);
        if (end.equals("AWAITING_PAYMENT")) {
            C.pay(token, bookingId);
            C.await(token, bookingId, "CONFIRMED", Duration.ofSeconds(180));
        } else {
            assertThat(end).isEqualTo("FAILED_SEATS_UNAVAILABLE");
            assertThat(C.seatRows(bookingId)).as("a failed booking owns no seat").isEmpty();
            Chaos.Response again = Chaos.waitForHold(C, C.customerToken("customer2"), show, List.of("A1"), Duration.ofSeconds(90));
            assertThat(again.status()).as("the seat is free again").isEqualTo(201);
        }
        settled("cseat");
        Chaos.report("crash/seat-reserving: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    /** CONFIRMING: Seat's confirm is blocked and Seat dies; the idempotent confirm is re-driven after the restart. */
    @Test
    void seatKilledWhileConfirming() {
        Instant t0 = Instant.now();
        String show = Chaos.show("cseat", 2);
        String token = C.customerToken("customer2");
        String bookingId = C.reserved(token, show, List.of("A1", "A2"));
        Lock lock = lock("SELECT 1 FROM seat.seat_booking WHERE booking_id = '" + bookingId + "' FOR UPDATE");
        C.pay(token, bookingId);
        Chaos.waitFor(Duration.ofSeconds(120), "CONFIRMING_SEATS", () -> "CONFIRMING_SEATS".equals(C.dbStatus(bookingId)));
        Chaos.pause(Duration.ofSeconds(2));
        C.kill("seat");
        lock.close();
        Chaos.pause(Duration.ofSeconds(5));
        assertThat(C.dbStatus(bookingId)).as("nothing confirms or refunds while Seat is down").isEqualTo("CONFIRMING_SEATS");
        C.up("seat");
        C.await(token, bookingId, "CONFIRMED", Duration.ofSeconds(240));
        assertThat(C.seatRows(bookingId)).hasSize(2).allMatch(r -> r.contains(":CONFIRMED:"));
        exactlyOnce(List.of(bookingId));
        settled("cseat");
        Chaos.report("crash/seat-confirming: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    // ---- under live traffic ----

    @Test
    void bookingKilledTwiceUnderTraffic() {
        underTraffic("cbrand", "booking", true);
    }

    @Test
    void paymentKilledTwiceUnderTraffic() {
        underTraffic("cprand", "payment", true);
    }

    @Test
    void seatKilledTwiceUnderTraffic() {
        underTraffic("csrand", "seat", false);
    }

    private void underTraffic(String tag, String service, boolean everyJourneyConfirms) {
        Instant t0 = Instant.now();
        Traffic traffic = new Traffic(C, tag, 6, 60, 12, Duration.ofMinutes(8), true).start();
        Chaos.waitFor(Duration.ofSeconds(90), "bookings in flight", () -> C.count(
                "SELECT count(*) FROM booking.booking WHERE show_id LIKE ?", "chaos-" + tag + "-%") >= 12);
        C.kill(service);
        Chaos.pause(Duration.ofSeconds(6));
        C.up(service);
        Chaos.report("crash/" + service + "-traffic: first kill " + Duration.between(t0, Instant.now()).toSeconds()
                + "s in, " + traffic.finished() + " journeys finished");
        Chaos.waitFor(Duration.ofSeconds(150), "more progress", () -> traffic.finished() >= 25
                || C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE ?", "chaos-" + tag + "-%") >= 50);
        C.kill(service);
        Chaos.pause(Duration.ofSeconds(3));
        C.up(service);
        List<Traffic.Result> results = traffic.await(Duration.ofMinutes(8));
        Chaos.report("crash/" + service + "-traffic: " + Traffic.summary(results));
        if (everyJourneyConfirms) {
            assertThat(results).filteredOn(r -> !r.outcome().equals("CONFIRMED")).as("journeys that did not end CONFIRMED").isEmpty();
        } else {
            assertThat(results).filteredOn(r -> !r.outcome().equals("CONFIRMED") && !r.outcome().equals("FAILED_SEATS_UNAVAILABLE"))
                    .as("journeys that ended any other way").isEmpty();
        }
        settled(tag);
        Chaos.report("crash/" + service + "-traffic: done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    // ---- shared assertions ----

    /** C3.2: one payment, one provider charge, one ticket per seat, each saga event once, for every booking. */
    private void exactlyOnce(List<String> bookingIds) {
        for (String id : bookingIds) {
            assertThat(C.count("SELECT count(*) FROM payment.payment WHERE booking_id = ?::uuid", id)).as("payments of %s", id).isEqualTo(1);
            assertThat(providerCharges(id)).as("provider charges of %s", id).isEqualTo(1);
            assertThat(C.count("SELECT count(*) FROM booking.ticket WHERE booking_id = ?::uuid AND status = 'UNUSED'", id))
                    .as("tickets of %s", id).isEqualTo(C.count("SELECT count(*) FROM booking.booking_seat WHERE booking_id = ?::uuid", id));
            for (String[] e : new String[][] {{"booking", "BookingConfirmed"}, {"booking", "TicketsIssued"},
                    {"payment", "PaymentSettled"}, {"seat", "SeatsConfirmed"}}) {
                assertThat(C.count("SELECT count(*) FROM " + e[0] + ".outbox WHERE body->>'type' = ? AND body::text LIKE ?", e[1], "%" + id + "%"))
                        .as("%s events of %s", e[1], id).isEqualTo(1);
            }
        }
    }

    private static long providerCharges(String bookingId) {
        String out = C.ledgerSql("SELECT count(*) FROM provider_payment WHERE reference = '" + bookingId + "'");
        return Long.parseLong(out.lines().reduce((a, b) -> b).orElse("-1").strip());
    }

    /** C3.1 and C3.3: nothing left transient, nothing leaked, every outbox published, audit complete. */
    private void settled(String tag) {
        Invariants inv = new Invariants(C);
        inv.bookingsSettled("chaos-" + tag + "-", Duration.ofMinutes(4));
        inv.outboxDrained(Duration.ofMinutes(2));
        inv.auditCaughtUp(Duration.ofMinutes(3));
        inv.all("crash/" + tag, "chaos-" + tag + "-");
    }

    /** Waits until the booking is {@code want} or has failed for good; returns which. */
    private String endOf(String token, String bookingId, Duration max, String want) {
        String[] last = new String[1];
        Chaos.waitFor(max, () -> "booking " + bookingId + " to end, last " + last[0], () -> {
            last[0] = C.dbStatus(bookingId);
            return last[0].equals(want) || Traffic.TERMINAL.contains(last[0]);
        });
        return last[0];
    }

    // ---- row locks that freeze a stage ----

    private static Lock lock(String sql) {
        Lock l = new Lock(sql);
        LOCKS.add(l);
        return l;
    }

    /** A transaction that holds a row lock until closed: Seat's statement on that row waits. */
    private static final class Lock implements AutoCloseable {
        private Connection connection;

        Lock(String sql) {
            try {
                connection = C.db();
                connection.setAutoCommit(false);
                try (Statement s = connection.createStatement()) {
                    s.execute(sql);
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() {
            if (connection == null) {
                return;
            }
            try {
                connection.rollback();
                connection.close();
            } catch (SQLException ignored) {
                // the connection is gone with the transaction
            } finally {
                connection = null;
            }
        }
    }
}
