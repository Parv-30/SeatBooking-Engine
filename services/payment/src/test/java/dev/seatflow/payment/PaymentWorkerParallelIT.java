package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.WorkerFixture;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * The parallel charge worker keeps what the single thread had: one claim per row, one charge per booking key, a
 * crashed worker's rows picked up again without a second charge, and nothing started while stopping.
 */
class PaymentWorkerParallelIT {

    private static final int N = 40;

    private static boolean allCaptured(WorkerFixture f, List<UUID> ids) {
        return ids.stream().allMatch(id -> !f.status(id).equals("INITIATED"));
    }

    @Test
    void severalReplicasTickingTogetherChargeEachPaymentOnce() throws Exception {
        try (WorkerFixture a = new WorkerFixture(); WorkerFixture b = new WorkerFixture()) {
            a.park();
            for (WorkerFixture f : List.of(a, b)) {
                f.stub.create("create-succeeded");
                f.stub.byReference("status-by-reference");
                f.stub.delay(40);
            }
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < N; i++) {
                ids.add(a.initiated());
            }
            ExecutorService ticks = Executors.newFixedThreadPool(4);
            List<Future<?>> runs = new ArrayList<>();
            // two replicas (own owner string and own provider stub), two overlapping tickers each
            for (WorkerFixture f : List.of(a, a, b, b)) {
                runs.add(ticks.submit(() -> {
                    for (int pass = 0; pass < 30 && !allCaptured(a, ids); pass++) {
                        f.worker.tick();
                    }
                }));
            }
            for (Future<?> run : runs) {
                run.get();
            }
            ticks.shutdown();

            List<String> keys = new ArrayList<>();
            a.stub.creates().forEach(c -> keys.add(c.header("Idempotency-Key")));
            b.stub.creates().forEach(c -> keys.add(c.header("Idempotency-Key")));
            assertThat(keys).hasSize(N);
            Set<String> distinct = new HashSet<>(keys);
            assertThat(distinct).hasSize(N);
            for (UUID id : ids) {
                assertThat(a.status(id)).isIn("CAPTURED", "SETTLED");
                assertThat(a.events("PaymentCaptured", id)).isEqualTo(1);
            }
        }
    }

    @Test
    void aCrashedBatchIsPickedUpOnceItsLeasesRunOutAndNothingIsChargedTwice() throws IOException {
        try (WorkerFixture f = new WorkerFixture()) {
            f.park();
            f.stub.create("create-succeeded");
            f.stub.byReference("status-by-reference");
            List<UUID> notSent = new ArrayList<>();
            List<UUID> mayHaveBeenSent = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                notSent.add(f.initiated());
                mayHaveBeenSent.add(f.initiated());
            }
            for (UUID id : notSent) {
                f.deadWorker(id);                               // claimed by a worker that died before its call
            }
            for (UUID id : mayHaveBeenSent) {                   // died with the request possibly on the wire
                f.jdbc.update("UPDATE payment SET status = 'CAPTURE_PENDING', lease_owner = 'dead-worker', "
                        + "lease_expires_at = now() - interval '1 second' WHERE payment_id = ?", id);
            }

            for (int pass = 0; pass < 4; pass++) {
                f.worker.tick();
            }

            // the rows that may have been sent are asked about, never sent again; the others are sent once
            assertThat(f.stub.creates()).hasSize(notSent.size());
            assertThat(f.stub.creates().stream().map(c -> c.header("Idempotency-Key")).distinct().count())
                    .isEqualTo(notSent.size());
            for (UUID id : notSent) {
                assertThat(f.status(id)).isIn("CAPTURED", "SETTLED");
            }
            for (UUID id : mayHaveBeenSent) {
                assertThat(f.status(id)).isNotIn("INITIATED", "CAPTURE_PENDING", "FAILED");
            }
        }
    }

    @Test
    void aWorkerThatIsStoppingStartsNothingAndHandsTheLeasesBack() throws IOException {
        try (WorkerFixture f = new WorkerFixture()) {
            f.park();
            f.stub.create("create-succeeded");
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                ids.add(f.initiated());
            }

            f.worker.stop();
            int handled = f.worker.tick();

            assertThat(handled).isZero();
            assertThat(f.stub.creates()).isEmpty();
            for (UUID id : ids) {
                assertThat(f.status(id)).isEqualTo("INITIATED");
                assertThat(f.jdbc.queryForObject("SELECT lease_owner FROM payment WHERE payment_id = ?", String.class, id))
                        .isNull();
            }
        }
    }

    @Test
    void moreThreadsThanTheProviderBulkheadNeverTurnsACallIntoAnUnknownPayment() throws IOException {
        try (WorkerFixture f = new WorkerFixture("--payment.worker.threads=64",
                "--resilience4j.bulkhead.instances.provider.max-concurrent-calls=6")) {
            f.park();
            f.stub.create("create-succeeded");
            f.stub.delay(80);
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                ids.add(f.initiated());
            }
            for (int pass = 0; pass < 10 && !allCaptured(f, ids); pass++) {
                f.worker.tick();
            }
            assertThat(f.stub.creates()).hasSize(24);
            for (UUID id : ids) {
                assertThat(f.status(id)).isEqualTo("CAPTURED");
            }
        }
    }
}
