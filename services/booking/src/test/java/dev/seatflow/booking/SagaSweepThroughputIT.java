package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.saga.SagaSweep;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Benchmark and guard of the sweep's confirm throughput: bookings are settled at a steady rate (as the consumer delivers
 * {@code PaymentSettled}) while the real scheduled sweep runs against a real Postgres and a Seat stub that takes
 * {@code seat latency} to confirm. It prints, per booking, the time from the settlement to CONFIRMED. The sweep is enabled by
 * reflection after the setup, so the same test measures the code before and after a change.
 */
@Testcontainers
class SagaSweepThroughputIT {

    private static final int BOOKINGS = Integer.getInteger("sweep.bench.bookings", 120);
    private static final int RATE_PER_SECOND = Integer.getInteger("sweep.bench.rate", 30);
    private static final long SEAT_LATENCY_MS = Long.getLong("sweep.bench.seatMs", 100);

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    private static String pricing() {
        StringBuilder seats = new StringBuilder();
        for (int i = 0; i < BOOKINGS; i++) {
            seats.append(i == 0 ? "" : ",").append("\"S").append(i).append("\":\"GOLD\"");
        }
        return "{\"shows\": {\"show-1\": {\"showVersion\": 1, \"status\": \"ON_SALE\", \"startsInHours\": 72, "
                + "\"venueTz\": \"Asia/Kolkata\", \"movieTitle\": \"The Long Night\", \"venueName\": \"Orion Cinemas\", "
                + "\"screenName\": \"Screen 2\", \"currency\": \"INR\", \"tiers\": {\"GOLD\": 25000}, \"seatTiers\": {"
                + seats + "}}}}";
    }

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.startWithPricing(POSTGRES, pricing(), System.getProperty("sweep.bench.args", "--x=1").split(","));
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @Test
    void settledBookingsAreConfirmedPromptlyAtASteadyRate() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < BOOKINGS; i++) {
            ids.add(h.paying("hold-bench-" + i, "S" + i));
        }
        h.seat.confirmLatency(Duration.ofMillis(SEAT_LATENCY_MS));
        enableSweep();

        Map<UUID, Long> settledAt = new ConcurrentHashMap<>();
        Map<UUID, Long> confirmedAt = new ConcurrentHashMap<>();
        long begin = System.nanoTime();
        Thread settler = new Thread(() -> {
            long gap = 1_000_000_000L / RATE_PER_SECOND;
            for (int i = 0; i < ids.size(); i++) {
                long due = begin + i * gap;
                while (System.nanoTime() < due) {
                    Thread.onSpinWait();
                }
                UUID id = ids.get(i);
                settledAt.put(id, System.nanoTime());
                h.deliver(Events.settled(id, h.paymentId(id), h.amount(id), false));
            }
        });
        settler.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos();
        while (confirmedAt.size() < BOOKINGS && System.nanoTime() < deadline) {
            long now = System.nanoTime();
            for (String s : h.jdbc.queryForList("SELECT booking_id::text FROM booking WHERE status = 'CONFIRMED'", String.class)) {
                confirmedAt.putIfAbsent(UUID.fromString(s), now);
            }
            Thread.sleep(25);
        }
        settler.join();
        long end = System.nanoTime();

        List<Double> waits = new ArrayList<>();
        for (UUID id : ids) {
            Long c = confirmedAt.get(id);
            if (c != null) {
                waits.add((c - settledAt.get(id)) / 1e9);
            }
        }
        Collections.sort(waits);
        System.out.printf("SWEEPBENCH bookings=%d rate=%d/s seatMs=%d confirmed=%d total=%.1fs median=%.2fs p95=%.2fs max=%.2fs%n",
                BOOKINGS, RATE_PER_SECOND, SEAT_LATENCY_MS, waits.size(), (end - begin) / 1e9,
                pct(waits, 0.5), pct(waits, 0.95), pct(waits, 1.0));
        assertThat(waits).as("every booking was confirmed").hasSize(BOOKINGS);
        assertThat(h.jdbc.queryForObject("SELECT count(*) FROM ticket", Integer.class)).isEqualTo(BOOKINGS);
    }

    private static double pct(List<Double> sorted, double p) {
        return sorted.isEmpty() ? Double.NaN : sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(p * sorted.size()) - 1));
    }

    private static void enableSweep() throws Exception {
        Field f = SagaSweep.class.getDeclaredField("enabled");
        f.setAccessible(true);
        f.set(h.sweep(), true);
    }
}
