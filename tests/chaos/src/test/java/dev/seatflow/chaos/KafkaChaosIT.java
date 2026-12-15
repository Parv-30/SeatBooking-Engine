package dev.seatflow.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Scenario 2, Kafka goes down under live traffic (invariants 7 and 8, RFC 0002 sections 6 and 12): the broker is
 * killed (SIGKILL) while bookings are in flight and brought back, then stopped gracefully once more and brought back.
 *
 * <ul>
 *   <li>C2.1 events written during the outage wait in the transactional outboxes (the backlog grows), and the
 *       outboxes drain to zero after the broker returns: nothing is lost;
 *   <li>C2.2 every journey that paid ends CONFIRMED, once: one ticket per seat, one payment, one provider charge,
 *       no event of the saga published twice (consumers deduplicate on eventId);
 *   <li>C2.3 every topic holds at least as many messages as the outbox rows published to it (nothing was dropped on
 *       the way; extra messages are the at-least-once duplicates the consumers absorbed, reported not asserted);
 *   <li>C2.4 Audit received every event and its chains have no GAP, LATE or CONFLICT row;
 *   <li>C2.5 (driver) {@code reconcile}, {@code reconcile -money} and {@code /audit -verify} are clean.
 * </ul>
 */
class KafkaChaosIT {

    private static final Chaos C = Chaos.get();
    private static final String TAG = "kafka";

    @BeforeAll
    static void seed() {
        C.seedShows(TAG, 8);
    }

    @Test
    void kafkaKilledAndStoppedUnderTraffic() {
        Instant t0 = Instant.now();
        Traffic traffic = new Traffic(C, TAG, 6, 90, 14, Duration.ofMinutes(8), true).start();

        // ---- outage 1: SIGKILL while bookings are in flight ----
        Chaos.waitFor(Duration.ofSeconds(90), "bookings in flight",
                () -> C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE 'chaos-kafka-%'") >= 14);
        long backlogBefore = C.outboxBacklog();
        C.kill("kafka");
        Instant killed = Instant.now();
        long inFlight = C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE 'chaos-kafka-%' "
                + "AND status NOT IN ('CONFIRMED','FAILED_SEATS_UNAVAILABLE','FAILED_PAYMENT','REFUNDED','EXPIRED','CANCELLED')");
        Chaos.report(TAG + " kafka killed " + Duration.between(t0, killed).toSeconds() + "s in, backlog before "
                + backlogBefore + ", " + inFlight + " bookings in flight");

        Chaos.pause(Duration.ofSeconds(30));
        long backlogDuring = C.outboxBacklog();
        long confirmedDuring = C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE 'chaos-kafka-%' AND status = 'CONFIRMED'");
        Chaos.report(TAG + " 30s into outage 1: outbox backlog " + backlogDuring + ", confirmed so far " + confirmedDuring);
        assertThat(backlogDuring).as("events written during the outage wait in the outboxes").isGreaterThan(backlogBefore);

        C.up("kafka");
        Chaos.report(TAG + " kafka back after " + Duration.between(killed, Instant.now()).toSeconds() + "s");
        Chaos.waitFor(Duration.ofMinutes(3), () -> "the outboxes to drain after outage 1, backlog " + C.outboxBacklog(),
                () -> C.outboxBacklog() == 0 || traffic.finished() >= 60);

        // ---- outage 2: a graceful stop later in the run ----
        Chaos.waitFor(Duration.ofSeconds(180), "more journeys to finish", () -> traffic.finished() >= 45
                || C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE 'chaos-kafka-%'") >= 80);
        C.compose("stop", "-t", "10", "kafka");
        Instant stopped = Instant.now();
        Chaos.pause(Duration.ofSeconds(20));
        Chaos.report(TAG + " 20s into outage 2 (graceful): outbox backlog " + C.outboxBacklog());
        C.up("kafka");
        Chaos.report(TAG + " kafka back after " + Duration.between(stopped, Instant.now()).toSeconds() + "s");

        // ---- everything finishes ----
        List<Traffic.Result> results = traffic.await(Duration.ofMinutes(8));
        Chaos.report(TAG + " traffic " + Traffic.summary(results));
        assertThat(results).filteredOn(r -> !r.outcome().equals("CONFIRMED"))
                .as("journeys that did not end CONFIRMED").isEmpty();

        Invariants inv = new Invariants(C);
        inv.bookingsSettled("chaos-kafka-", Duration.ofMinutes(3));
        Instant drainStart = Instant.now();
        inv.outboxDrained(Duration.ofMinutes(3));
        Chaos.report(TAG + " outboxes drained " + Duration.between(drainStart, Instant.now()).toSeconds()
                + "s after the last journey");
        inv.auditCaughtUp(Duration.ofMinutes(3));

        assertThat(C.count("SELECT count(*) FROM booking.booking WHERE show_id LIKE 'chaos-kafka-%' AND status = 'CONFIRMED'"))
                .as("one CONFIRMED booking per journey").isEqualTo(results.size());
        assertThat(inv.confirmedSeats("chaos-kafka-")).as("one confirmed seat per journey").isEqualTo(results.size());
        inv.all("kafka", "chaos-kafka-");

        // C2.3: no topic holds fewer messages than rows were published to it
        for (String topic : C.column("SELECT DISTINCT topic FROM (SELECT topic FROM seat.outbox UNION ALL SELECT topic FROM "
                + "booking.outbox UNION ALL SELECT topic FROM payment.outbox UNION ALL SELECT topic FROM catalog.outbox) t ORDER BY 1")) {
            long rows = C.count("SELECT (SELECT count(*) FROM seat.outbox WHERE topic = ?) + (SELECT count(*) FROM booking.outbox "
                    + "WHERE topic = ?) + (SELECT count(*) FROM payment.outbox WHERE topic = ?) + (SELECT count(*) FROM catalog.outbox "
                    + "WHERE topic = ?)", topic, topic, topic, topic);
            long messages = messages(topic);
            Chaos.report(TAG + " topic " + topic + ": " + rows + " outbox rows, " + messages + " messages ("
                    + (messages - rows) + " duplicate publishes absorbed by the consumers)");
            assertThat(messages).as("messages in %s", topic).isGreaterThanOrEqualTo(rows);
        }
        Chaos.report(TAG + " done in " + Duration.between(t0, Instant.now()).toSeconds() + "s");
    }

    /** Sum of the end offsets of the topic's partitions (the topics are never compacted or trimmed in a test run). */
    private static long messages(String topic) {
        String out = C.compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-get-offsets.sh", "--bootstrap-server",
                "localhost:19092", "--topic", topic, "--time", "-1");
        long sum = 0;
        for (String line : out.split("\\R")) {
            String[] p = line.strip().split(":");
            if (p.length == 3 && p[0].equals(topic)) {
                sum += Long.parseLong(p[2]);
            }
        }
        return sum;
    }
}
