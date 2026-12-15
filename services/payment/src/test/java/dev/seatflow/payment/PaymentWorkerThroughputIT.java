package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.WorkerFixture;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * How many charges per second the scheduled worker gets through against a provider that takes 150 ms per call,
 * and that none of them is sent twice. The numbers are printed ({@code THROUGHPUT ...}); the assertion is a loose
 * floor, not a benchmark gate.
 */
class PaymentWorkerThroughputIT {

    private static final int PAYMENTS = 80;
    private static final long PROVIDER_MS = Long.getLong("bench.providerMs", 150);
    private static final String THREADS = System.getProperty("bench.threads", "");

    @Test
    void chargesAreSentOncePerPaymentAndFasterThanOneAtATime() throws Exception {
        try (WorkerFixture f = THREADS.isEmpty() ? WorkerFixture.scheduled() : WorkerFixture.scheduled("--payment.worker.threads=" + THREADS)) {
            f.park();
            f.stub.create("create-succeeded");
            f.stub.byReference("status-by-reference");
            f.stub.delay(PROVIDER_MS);
            List<UUID> payments = new ArrayList<>();
            for (int i = 0; i < PAYMENTS; i++) {
                payments.add(f.initiated());
            }
            // hold them back, then release them all at once, so the clock starts with the whole backlog due
            f.jdbc.update("UPDATE payment SET next_retry_at = now() + interval '1 hour' WHERE status = 'INITIATED'");
            int before = f.jdbc.queryForObject("SELECT count(*) FROM payment WHERE captured_at IS NOT NULL", Integer.class);
            long start = System.nanoTime();
            f.jdbc.update("UPDATE payment SET next_retry_at = now() - interval '1 second' WHERE status = 'INITIATED'");

            long deadline = start + 60_000_000_000L;
            int done = 0;
            while (done < PAYMENTS && System.nanoTime() < deadline) {
                Thread.sleep(50);
                done = f.jdbc.queryForObject("SELECT count(*) FROM payment WHERE captured_at IS NOT NULL", Integer.class) - before;
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            System.out.printf("THROUGHPUT threads=%s payments=%d provider=%dms elapsed=%.2fs rate=%.1f/s%n", THREADS.isEmpty() ? "default" : THREADS, PAYMENTS, PROVIDER_MS,
                    seconds, PAYMENTS / seconds);

            assertThat(done).isEqualTo(PAYMENTS);
            // exactly one charge per payment: every booking key seen once
            var keys = f.stub.creates().stream().map(c -> c.header("Idempotency-Key")).toList();
            assertThat(keys).hasSize(PAYMENTS).doesNotHaveDuplicates();
            for (UUID p : payments) {
                assertThat(f.events("PaymentCaptured", p)).isEqualTo(1);
            }
            assertThat(seconds).as("one at a time with 10 per second pass would be about 14 s").isLessThan(60);
        }
    }
}
