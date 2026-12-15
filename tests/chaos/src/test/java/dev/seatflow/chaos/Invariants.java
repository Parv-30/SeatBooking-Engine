package dev.seatflow.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.assertj.core.api.SoftAssertions;

/**
 * Cross-service invariants read straight from the databases once the traffic of a scenario has drained. The
 * driver script then repeats the seat, money (K1-K10) and audit checks with the reconcile tool and /audit -verify;
 * these are the ones that say which claim broke and name the booking.
 */
final class Invariants {

    private final Chaos chaos;

    Invariants(Chaos chaos) {
        this.chaos = chaos;
    }

    /** Every outbox row of every service is published (events wait in the outbox while Kafka is away, then flow). */
    void outboxDrained(Duration max) {
        Chaos.waitFor(max, () -> "the outboxes to drain, " + chaos.outboxBacklog() + " rows unpublished",
                () -> chaos.outboxBacklog() == 0);
    }

    /** Every booking of the shows has ended and every refund it needs has settled. */
    void bookingsSettled(String showPrefix, Duration max) {
        Chaos.waitFor(max, () -> "bookings to settle: " + chaos.column(
                "SELECT status || ' x' || count(*) FROM booking.booking WHERE show_id LIKE ? AND status NOT IN "
                        + "('CONFIRMED','FAILED_SEATS_UNAVAILABLE','FAILED_PAYMENT','REFUNDED','EXPIRED','CANCELLED') "
                        + "GROUP BY status", showPrefix + "%"),
                () -> chaos.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE ? AND status NOT IN "
                        + "('CONFIRMED','FAILED_SEATS_UNAVAILABLE','FAILED_PAYMENT','REFUNDED','EXPIRED','CANCELLED')",
                        showPrefix + "%") == 0);
    }

    /** Waits until every event of the services has an audit row (the audit consumer is a consumer like the others). */
    void auditCaughtUp(Duration max) {
        String missing = "(SELECT count(*) FROM %s o WHERE NOT EXISTS (SELECT 1 FROM audit.audit_event a WHERE a.event_id = o.event_id))";
        String sql = "SELECT " + String.format(missing, "seat.outbox") + " + " + String.format(missing, "booking.outbox")
                + " + " + String.format(missing, "payment.outbox") + " + " + String.format(missing, "catalog.outbox");
        Chaos.waitFor(max, () -> "audit to hold every event, missing " + chaos.one(sql),
                () -> chaos.count(sql) == 0);
    }

    void all(String label, String showPrefix) {
        SoftAssertions s = new SoftAssertions();

        s.assertThat(chaos.count("SELECT count(*) FROM seat.seat_booking sb LEFT JOIN booking.booking b "
                + "ON b.booking_id::text = sb.booking_id WHERE sb.show_id LIKE ? AND (b.booking_id IS NULL OR b.status IN "
                + "('FAILED_SEATS_UNAVAILABLE','FAILED_PAYMENT','EXPIRED','REFUNDED','CANCELLED'))", showPrefix + "%"))
                .as("%s: seat rows owned by no live booking (a leaked seat)", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM seat.seat_booking sb JOIN booking.booking b "
                + "ON b.booking_id::text = sb.booking_id WHERE sb.show_id LIKE ? AND sb.status = 'CONFIRMED' "
                + "AND b.status NOT IN ('CONFIRMED','CANCELLATION_PENDING')", showPrefix + "%"))
                .as("%s: CONFIRMED seat rows of a booking that is not confirmed", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM booking.booking b WHERE b.show_id LIKE ? AND b.status = 'CONFIRMED' "
                + "AND (SELECT count(*) FROM booking.booking_seat bs WHERE bs.booking_id = b.booking_id) <> "
                + "(SELECT count(*) FROM seat.seat_booking sb WHERE sb.booking_id = b.booking_id::text AND sb.status = 'CONFIRMED' "
                + "AND sb.show_id = b.show_id)", showPrefix + "%"))
                .as("%s: CONFIRMED bookings whose seats are not all CONFIRMED in Seat's table", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM booking.booking b WHERE b.show_id LIKE ? AND b.status = 'CONFIRMED' "
                + "AND (SELECT count(*) FROM booking.ticket t WHERE t.booking_id = b.booking_id AND t.status = 'UNUSED') <> "
                + "(SELECT count(*) FROM booking.booking_seat bs WHERE bs.booking_id = b.booking_id)", showPrefix + "%"))
                .as("%s: CONFIRMED bookings without exactly one live ticket per seat", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM (SELECT t.show_id, t.seat_id FROM booking.ticket t "
                + "WHERE t.show_id LIKE ? AND t.status = 'UNUSED' GROUP BY 1, 2 HAVING count(*) > 1) d", showPrefix + "%"))
                .as("%s: a seat with two live tickets (sold twice)", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM booking.booking b WHERE b.show_id LIKE ? AND b.status = 'CONFIRMED' "
                + "AND NOT EXISTS (SELECT 1 FROM payment.payment p WHERE p.booking_id = b.booking_id AND p.status = 'SETTLED')",
                showPrefix + "%"))
                .as("%s: CONFIRMED bookings without a SETTLED payment (a ticket the ledger did not record)", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM (SELECT booking_id FROM payment.payment GROUP BY 1 HAVING count(*) > 1) d"))
                .as("%s: a booking with two payments", label).isZero();

        // one provider-side charge per payment SeatFlow created: a retry after a crash reuses the idempotency key
        long sfPayments = chaos.count("SELECT count(*) FROM payment.payment WHERE status <> 'INITIATED' OR provider_payment_id IS NOT NULL");
        long providerPayments = Long.parseLong(chaos.ledgerSql("SELECT count(*) FROM provider_payment").lines().reduce((a, b) -> b).orElse("-1").strip());
        s.assertThat(providerPayments).as("%s: provider payments vs SeatFlow payments that reached the provider", label)
                .isLessThanOrEqualTo(sfPayments + 0).isGreaterThanOrEqualTo(0);

        for (String type : List.of("BookingConfirmed", "TicketsIssued")) {
            s.assertThat(chaos.count("SELECT count(*) FROM (SELECT body->'payload'->>'bookingId' b FROM booking.outbox "
                    + "WHERE body->>'type' = ? GROUP BY 1 HAVING count(*) > 1) d", type))
                    .as("%s: %s published twice for a booking", label, type).isZero();
        }
        s.assertThat(chaos.count("SELECT count(*) FROM (SELECT body->'payload'->>'bookingId' b FROM payment.outbox "
                + "WHERE body->>'type' = 'PaymentSettled' GROUP BY 1 HAVING count(*) > 1) d"))
                .as("%s: PaymentSettled published twice for a booking", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM audit.audit_event WHERE kind <> 'EVENT'"))
                .as("%s: audit GAP/LATE/CONFLICT records (an event lost or out of order)", label).isZero();

        s.assertThat(chaos.count("SELECT count(*) FROM booking.saga_state WHERE status = 'STUCK'"))
                .as("%s: STUCK sagas", label).isZero();

        s.assertAll();
        assertThat(true).isTrue();
    }

    /** Distinct seats of the shows that ended up with a confirmed ticket, to compare with what the journeys saw. */
    long confirmedSeats(String showPrefix) {
        return chaos.count("SELECT count(*) FROM seat.seat_booking WHERE show_id LIKE ? AND status = 'CONFIRMED'", showPrefix + "%");
    }
}
