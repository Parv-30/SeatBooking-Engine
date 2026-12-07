package dev.seatflow.platform.outbox;

import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.RetriableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes unpublished outbox rows, at least once. A batch is locked with FOR UPDATE SKIP LOCKED,
 * so any number of replicas take disjoint batches; a row is marked only after the broker acked it,
 * in the same transaction. A crash in between delivers it again with the same eventId, which
 * consumers deduplicate. Kafka order is never business order: consumers order by aggregateSeq.
 */
public class OutboxRelay implements SmartLifecycle, DisposableBean {

    /** Some rows of a batch were not acked; they stay unpublished and are tried again. */
    public static class PublishException extends RuntimeException {
        PublishException(Throwable cause) {
            super("outbox publish failed: " + cause.getClass().getName(), cause);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 200;
    private static final Duration PRODUCE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration IDLE = Duration.ofMillis(200);
    private static final Duration BACKOFF_BASE = Duration.ofMillis(250);
    private static final Duration BACKOFF_MAX = Duration.ofSeconds(5);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(20);

    private record Row(long id, String eventId, String topic, String key, String body) {}

    private record Outcome(int published, Throwable failure) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Producer<String, byte[]> producer;
    private Runnable afterProduce = () -> {};
    private volatile Thread worker;
    private volatile CountDownLatch stopping = new CountDownLatch(0);

    public OutboxRelay(JdbcTemplate jdbc, PlatformTransactionManager transactions, Producer<String, byte[]> producer) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setTimeout((int) PRODUCE_TIMEOUT.toSeconds() * 3);
        this.producer = producer;
    }

    /** Test seam: runs after the broker acked and before the rows are marked. */
    void afterProduce(Runnable hook) {
        this.afterProduce = hook;
    }

    /**
     * Relays one batch.
     *
     * @return the number of rows marked published
     * @throws PublishException when a row could not be published; acked rows are still marked
     */
    public int runOnce() {
        Outcome outcome = Objects.requireNonNull(transaction.execute(status -> publishBatch()));
        if (outcome.failure() != null) {
            throw new PublishException(outcome.failure());
        }
        return outcome.published();
    }

    private Outcome publishBatch() {
        List<Row> rows = jdbc.query(
                "SELECT id, event_id::text, topic, key, body::text FROM outbox WHERE published_at IS NULL "
                        + "ORDER BY id LIMIT " + BATCH_SIZE + " FOR UPDATE SKIP LOCKED",
                (rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
        if (rows.isEmpty()) {
            return new Outcome(0, null);
        }
        long deadline = System.nanoTime() + PRODUCE_TIMEOUT.toNanos();
        Throwable failure = null;
        List<Row> sent = new ArrayList<>();
        List<Future<RecordMetadata>> results = new ArrayList<>();
        // A topic that is unreachable costs one send timeout per batch, not one per row.
        Set<String> unreachable = new HashSet<>();
        for (Row row : rows) {
            if (System.nanoTime() > deadline) {
                failure = failure == null ? new TimeoutException("batch deadline") : failure;
                break;
            }
            if (unreachable.contains(row.topic())) {
                continue;
            }
            var record = new ProducerRecord<>(row.topic(), row.key(), row.body().getBytes(StandardCharsets.UTF_8));
            record.headers().add("eventId", row.eventId().getBytes(StandardCharsets.UTF_8));
            Future<RecordMetadata> result = producer.send(record);
            if (result.isDone()) {
                Throwable immediate = errorOf(result, deadline);
                if (immediate instanceof RetriableException) {
                    unreachable.add(row.topic());
                }
            }
            sent.add(row);
            results.add(result);
        }
        List<Long> acked = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            Throwable error = errorOf(results.get(i), deadline);
            if (error == null) {
                acked.add(sent.get(i).id());
            } else if (failure == null) {
                failure = error;
            }
        }
        afterProduce.run();
        if (!acked.isEmpty()) {
            jdbc.update(connection -> {
                PreparedStatement update =
                        connection.prepareStatement("UPDATE outbox SET published_at = now() WHERE id = ANY(?)");
                Array ids = connection.createArrayOf("bigint", acked.toArray());
                update.setArray(1, ids);
                return update;
            });
        }
        return new Outcome(acked.size(), failure);
    }

    /** Null when the record was acked. */
    private static Throwable errorOf(Future<RecordMetadata> result, long deadline) {
        try {
            result.get(Math.max(0, deadline - System.nanoTime()) + TimeUnit.SECONDS.toNanos(1), TimeUnit.NANOSECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (TimeoutException e) {
            return e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }

    @Override
    public synchronized void start() {
        if (worker != null) {
            return;
        }
        stopping = new CountDownLatch(1);
        worker = new Thread(this::run, "outbox-relay");
        worker.start();
    }

    private void run() {
        CountDownLatch stop = stopping;
        int failures = 0;
        Duration wait = Duration.ZERO;
        try {
            while (!stop.await(wait.toNanos(), TimeUnit.NANOSECONDS)) {
                try {
                    wait = runOnce() == 0 ? IDLE : Duration.ZERO;
                    failures = 0;
                } catch (RuntimeException e) {
                    failures++;
                    wait = backoff(failures);
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    LOG.atWarn()
                            .addKeyValue("exceptionType", cause.getClass().getName())
                            .addKeyValue("failures", failures)
                            .addKeyValue("retryInMs", wait.toMillis())
                            .log("outbox relay failed");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Exponential, with jitter in [d/2, d]. */
    private static Duration backoff(int failures) {
        long millis = Math.min(BACKOFF_MAX.toMillis(), BACKOFF_BASE.toMillis() << Math.min(failures - 1, 10));
        return Duration.ofMillis(millis / 2 + ThreadLocalRandom.current().nextLong(millis / 2 + 1));
    }

    /** Lets the batch in flight finish; no thread interrupt. */
    @Override
    public synchronized void stop() {
        Thread running = worker;
        if (running == null) {
            return;
        }
        stopping.countDown();
        try {
            running.join(STOP_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        worker = null;
    }

    @Override
    public boolean isRunning() {
        return worker != null;
    }

    @Override
    public void destroy() {
        stop();
        producer.close(Duration.ofSeconds(5));
    }
}
