package dev.seatflow.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Scenario 1, Redis dies (invariant 5, RFC 0001 section 9, RFC 0003 section 2.1): the container is killed under live
 * traffic and brought back, once with its data (AOF on the volume) and once with the volume wiped.
 *
 * <ul>
 *   <li>C1.1 while Redis is down every hold is refused with 503 and nothing is created in Postgres;
 *   <li>C1.2 reservations already in Postgres (PENDING_PAYMENT, CONFIRMED) are untouched;
 *   <li>C1.3 a booking that was paying when Redis died, and one paid during the outage, still CONFIRM;
 *   <li>C1.4 after Redis returns the fencing generation is bumped, a hold taken before the crash is void, new holds work;
 *   <li>C1.5 no seat is sold twice: seats owned in Postgres stay refused to everyone else after Redis lost its data;
 *   <li>C1.6 every journey of the background traffic ends CONFIRMED, FAILED_SEATS_UNAVAILABLE or was refused at the
 *       hold with 503, never stuck; the invariants and (driver) reconcile hold.
 * </ul>
 */
class RedisChaosIT {

    private static final Chaos C = Chaos.get();
    private static final Set<String> ALLOWED = Set.of("CONFIRMED", "FAILED_SEATS_UNAVAILABLE", "HOLD_503");

    @BeforeAll
    static void seed() {
        C.seedShows("redis", 8);
        C.seedShows("rloss", 8);
    }

    @Test
    void redisKilledAndRestartedWithItsData() {
        scenario("redis", false);
    }

    @Test
    void redisKilledAndRestartedWithDataLoss() {
        scenario("rloss", true);
    }

    private void scenario(String tag, boolean dataLoss) {
        String c1 = C.customerToken("customer1");
        String c2 = C.customerToken("customer2");
        // one active hold per user per show, a reserved booking included: each fixture has a (user, show) of its own
        String s5 = Chaos.show(tag, 5);
        String s6 = Chaos.show(tag, 6);
        String s7 = Chaos.show(tag, 7);
        String heldShow = Chaos.show(tag, 8);
        Instant t0 = Instant.now();

        // ---- arrange: the states Redis must not be able to damage ----
        String confirmed = C.confirmedBooking(c1, s5, List.of("A1"));
        String paidDuring = C.reserved(c1, s6, List.of("A1"));
        String paidAfter = C.reserved(c2, s5, List.of("A2"));
        String payingNow = C.reserved(c1, s7, List.of("A1"));
        Chaos.Hold oldHold = C.hold(c2, heldShow, List.of("A1")); // a hold in Redis only, never booked before the crash
        long generationBefore = C.generation();

        // the payment of payingNow is in flight (the provider is frozen) when Redis dies
        C.pause("ledger-service");
        try {
            C.pay(c1, payingNow);
            Chaos.waitFor(Duration.ofSeconds(60), "the payment of " + payingNow + " to be created",
                    () -> C.count("SELECT count(*) FROM payment.payment WHERE booking_id = ?::uuid", payingNow) == 1);

            Traffic traffic = new Traffic(C, tag, 4, 60, 8, Duration.ofMinutes(6), false).start();
            Chaos.waitFor(Duration.ofSeconds(60), "traffic to get going", () -> traffic.finished() >= 3
                    || C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE ?", "chaos-" + tag + "-%") >= 8);
            List<String> reservedBefore = fixtureRows(tag);

            // ---- the crash ----
            C.kill("redis");
            Instant killed = Instant.now();
            Chaos.report(tag + " redis killed " + Duration.between(t0, killed).toSeconds() + "s into the scenario");

            // C1.1 holds fail closed
            String refusedSeat = Chaos.seat(99);
            for (int i = 0; i < 6; i++) {
                Chaos.Response r = holdUntilNot429(c1, heldShow, List.of(refusedSeat));
                assertThat(r.status()).as("hold %d with Redis down: %s", i, r).isEqualTo(503);
                Chaos.pause(Duration.ofMillis(700));
            }
            assertThat(C.count("SELECT count(*) FROM seat.seat_booking WHERE show_id = ? AND seat_id = ?",
                    heldShow, refusedSeat)).as("no row for a refused hold").isZero();

            // C1.2 the reservations of the fixture show are exactly what they were (status may only advance)
            assertThat(stripStatus(fixtureRows(tag))).as("seat rows of the fixture show during the outage")
                    .isEqualTo(stripStatus(reservedBefore));

            // C1.3 the paying booking, and one paid now, confirm with Redis still down
            C.unpause("ledger-service");
            C.pay(c1, paidDuring);
            C.await(c1, payingNow, "CONFIRMED", Duration.ofSeconds(180));
            C.await(c1, paidDuring, "CONFIRMED", Duration.ofSeconds(180));
            Chaos.Response stillDown = holdUntilNot429(c1, heldShow, List.of(refusedSeat));
            assertThat(stillDown.status()).as("Redis was still down when both confirmed: %s", stillDown).isEqualTo(503);
            Chaos.report(tag + " confirmed with Redis down " + Duration.between(killed, Instant.now()).toSeconds()
                    + "s after the kill");
            // keep Redis down a little longer, for the traffic to hit the outage
            Chaos.pause(Duration.ofSeconds(5));

            // ---- the return ----
            Instant restart = Instant.now();
            if (dataLoss) {
                C.wipeRedis();
            }
            C.up("redis");
            String oldRecord = C.redisCli("EXISTS", "'holdrec:{" + heldShow + "}:" + oldHold.holdId() + "'");
            Chaos.report(tag + " the pre-crash hold record is " + ("1".equals(oldRecord) ? "still" : "no longer")
                    + " in Redis after the restart");
            if (dataLoss) {
                assertThat(oldRecord).as("Redis came back without its data").isEqualTo("0");
            }
            Chaos.waitFor(Duration.ofSeconds(120), "the generation to be bumped, still " + C.generation(),
                    () -> C.generation() > generationBefore);
            Chaos.report(tag + " generation " + generationBefore + " -> " + C.generation() + " "
                    + Duration.between(restart, Instant.now()).toSeconds() + "s after Redis restarted");
            Chaos.Response fresh = Chaos.waitForHold(C, c1, heldShow, List.of(refusedSeat), Duration.ofSeconds(120));
            assertThat(fresh.status()).as("a new hold after the bump: %s", fresh).isEqualTo(201);
            Chaos.report(tag + " holds work again " + Duration.between(restart, Instant.now()).toSeconds()
                    + "s after Redis restarted");

            // C1.4 the hold of before the crash is void: it can never become a reservation
            Chaos.Response late = C.createBooking(c2, oldHold);
            if (late.status() == 200 || late.status() == 201) {
                C.await(c2, late.text("bookingId"), "FAILED_SEATS_UNAVAILABLE", Duration.ofSeconds(120));
            } else {
                assertThat(late.status()).as("an old hold must be refused: %s", late).isBetween(400, 499);
            }
            assertThat(C.count("SELECT count(*) FROM seat.seat_booking WHERE show_id = ? AND seat_id = 'A1'", heldShow))
                    .as("the old hold's seat was never reserved").isZero();

            // the reservation survived Redis: paying after the return confirms it
            C.pay(c2, paidAfter);
            C.await(c2, paidAfter, "CONFIRMED", Duration.ofSeconds(120));
            assertThat(C.seatRows(paidAfter)).singleElement().asString().startsWith("A2:CONFIRMED:");
            assertThat(C.seatRows(confirmed)).singleElement().asString().startsWith("A1:CONFIRMED:");

            // C1.5 owned seats stay refused to others, even after Redis lost every key. The prober is always a user that holds
            // nothing on that show (a user whose reservation straddled the crash may carry a stale hold key, see the finding
            // probe below), so a 409 can only be the seat itself being owned, never ACTIVE_HOLD_EXISTS
            Instant probing = Instant.now();
            for (Object[] owned : new Object[][] {{c1, s5, "A1"}, {c1, s5, "A2"}, {c2, s6, "A1"}, {c2, s7, "A1"}}) {
                Chaos.Response r = Chaos.waitForRefusalOrHold(C, (String) owned[0], (String) owned[1], List.of((String) owned[2]),
                        Duration.ofSeconds(120));
                assertThat(r.status()).as("owned seat %s of %s must not be holdable: %s", owned[2], owned[1], r).isEqualTo(409);
                assertThat(r.text("code")).as("why: %s", r).isEqualTo("SEAT_ALREADY_HELD");
            }
            Chaos.report(tag + " owned seats refused (409 SEAT_ALREADY_HELD) " + Duration.between(restart, Instant.now()).toSeconds()
                    + "s after Redis restarted (" + Duration.between(probing, Instant.now()).toSeconds() + "s of probing)");

            // FINDING probe (reported, not asserted): c1's booking on show 6 confirmed while Redis was down, so Seat could not drop
            // its consumed hold; with Redis's data kept the old uhold key outlives the generation bump and refuses c1 any hold on
            // that show (ACTIVE_HOLD_EXISTS) until the key's own TTL. Safe (a refusal), but a customer locked out of a show.
            Chaos.Response stale = null;
            for (int i = 0; i < 20; i++) {
                stale = holdUntilNot429(c1, s6, List.of("A10"));
                if (stale.status() != 409) {
                    break;
                }
                Chaos.pause(Duration.ofSeconds(1));
            }
            Chaos.report(tag + " FINDING-PROBE a customer whose booking confirmed during the outage asks for a hold 20s later: HTTP "
                    + stale.status() + " " + stale.text("code"));

            // C1.6 the traffic
            List<Traffic.Result> results = traffic.await(Duration.ofMinutes(8));
            Chaos.report(tag + " traffic " + Traffic.summary(results));
            assertThat(results).filteredOn(r -> !ALLOWED.contains(r.outcome()))
                    .as("journeys that ended any other way").isEmpty();
            assertThat(Traffic.count(results, "HOLD_503")).as("the outage refused some holds").isPositive();
        } finally {
            C.unpause("ledger-service");
        }

        Invariants inv = new Invariants(C);
        inv.bookingsSettled("chaos-" + tag + "-", Duration.ofMinutes(3));
        inv.outboxDrained(Duration.ofMinutes(2));
        inv.auditCaughtUp(Duration.ofMinutes(3));
        inv.all("redis/" + tag, "chaos-" + tag + "-");
        Chaos.report(tag + " done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    /** Seat rows of the fixture shows 5 to 7 of the tag. */
    private static List<String> fixtureRows(String tag) {
        List<String> rows = new java.util.ArrayList<>();
        for (int n = 5; n <= 7; n++) {
            rows.addAll(C.allSeatRows(Chaos.show(tag, n)));
        }
        return rows;
    }

    private static Chaos.Response holdUntilNot429(String token, String show, List<String> seats) {
        Chaos.Response[] last = new Chaos.Response[1];
        Chaos.waitFor(Duration.ofSeconds(30), () -> "a hold answer other than 429, last: " + last[0], () -> {
            try {
                last[0] = C.holdResponse(token, show, seats);
            } catch (UncheckedIOException e) {
                last[0] = new Chaos.Response(0, Chaos.JSON.missingNode(), e.toString());
            }
            return last[0].status() != 429;
        });
        return last[0];
    }

    /** The rows as {@code show:seat:booking}: the status of a row may advance (PENDING_PAYMENT to CONFIRMED), its owner may not. */
    private static List<String> stripStatus(List<String> rows) {
        return rows.stream().map(r -> {
            String[] p = r.split(":");
            return p[0] + ":" + p[1] + ":" + p[2];
        }).toList();
    }
}
