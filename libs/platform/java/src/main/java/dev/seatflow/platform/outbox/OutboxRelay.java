package dev.seatflow.platform.outbox;

import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.InvalidRecordException;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.RetriableException;
import org.apache.kafka.common.errors.SerializationException;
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
 *
 * <p>A topic (or a single oversized row) that fails is left out of the next batches for a while,
 * doubling from 1 s to 30 s, so that it can neither fill every batch nor slow the others down.
 */
public class OutboxRelay implements SmartLifecycle, DisposableBean {

    /** Some rows of a batch were not acked; they stay unpublished and are tried again. */
    public static class PublishException extends RuntimeException {
        private final int published;

        PublishException(int published, Throwable cause) {
            super("outbox publish failed: " + cause.getClass().getName(), cause);
            this.published = published;
        }

        /** Rows of the same batch that were published and marked. */
        public int published() {
            return published;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 200;
    private static final Duration PRODUCE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration IDLE = Duration.ofMillis(200);
    private static final Duration BACKOFF_BASE = Duration.ofMillis(250);
    private static final Duration BACKOFF_MAX = Duration.ofSeconds(5);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration COOLDOWN_MAX = Duration.ofSeconds(30);

    private record Row(long id, String eventId, String topic, String key, String body, String traceparent) {}

    private static final TextMapGetter<String> TRACEPARENT = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String traceparent) {
            return List.of("traceparent");
        }

        @Override
        public String get(String traceparent, String key) {
            return "traceparent".equals(key) ? traceparent : null;
        }
    };

    private record Outcome(int published, Throwable failure) {}

    /** Until when (System.nanoTime) a topic or row is skipped, and how often it failed in a row. */
    private record Cooldown(long until, int failures) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Producer<String, byte[]> producer;
    private final Map<String, Cooldown> failingTopics = new ConcurrentHashMap<>();
    private final Map<Long, Cooldown> failingRows = new ConcurrentHashMap<>();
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
            throw new PublishException(outcome.published(), outcome.failure());
        }
        return outcome.published();
    }

    private Outcome publishBatch() {
        List<Row> rows = selectBatch();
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
            Context context = Context.current();
            if (row.traceparent() != null) {
                record.headers().add("traceparent", row.traceparent().getBytes(StandardCharsets.UTF_8));
                context = W3CTraceContextPropagator.getInstance().extract(context, row.traceparent(), TRACEPARENT);
            }
            Future<RecordMetadata> result;
            // Current during the send, so that the agent's producer span belongs to the request that wrote the row.
            try (Scope ignored = context.makeCurrent()) {
                result = producer.send(record);
            } catch (KafkaException e) {
                result = CompletableFuture.failedFuture(e);
            }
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
        Set<String> failed = new HashSet<>();
        for (int i = 0; i < results.size(); i++) {
            Row row = sent.get(i);
            Throwable error = errorOf(results.get(i), deadline);
            if (error == null) {
                acked.add(row.id());
                failingRows.remove(row.id());
                if (!failed.contains(row.topic())) {
                    failingTopics.remove(row.topic());
                }
                continue;
            }
            failure = failure == null ? error : failure;
            if (isRowSpecific(error)) {
                coolDown(failingRows, row.id());
                warn(row, error);
            } else if (failed.add(row.topic())) {
                coolDown(failingTopics, row.topic());
                warn(row, error);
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

    private List<Row> selectBatch() {
        long now = System.nanoTime();
        Object[] topics = cooling(failingTopics, now);
        Object[] ids = cooling(failingRows, now);
        return jdbc.query(connection -> {
            PreparedStatement select = connection.prepareStatement(
                    "SELECT id, event_id::text, topic, key, body::text, traceparent FROM outbox "
                            + "WHERE published_at IS NULL "
                            + "AND topic <> ALL(?) AND id <> ALL(?) "
                            + "ORDER BY id LIMIT " + BATCH_SIZE + " FOR UPDATE SKIP LOCKED");
            select.setArray(1, connection.createArrayOf("text", topics));
            select.setArray(2, connection.createArrayOf("bigint", ids));
            return select;
        }, (rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6)));
    }

    private static <K> Object[] cooling(Map<K, Cooldown> failing, long now) {
        return failing.entrySet().stream()
                .filter(e -> e.getValue().until() - now > 0)
                .map(Map.Entry::getKey)
                .toArray();
    }

    private static <K> void coolDown(Map<K, Cooldown> failing, K key) {
        failing.compute(key, (k, previous) -> {
            int failures = previous == null ? 1 : previous.failures() + 1;
            long millis = Math.min(COOLDOWN_MAX.toMillis(), 1000L << Math.min(failures - 1, 10));
            return new Cooldown(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis), failures);
        });
    }

    /** Errors caused by this one record; everything else is treated as a problem of its topic. */
    private static boolean isRowSpecific(Throwable error) {
        return error instanceof RecordTooLargeException
                || error instanceof SerializationException
                || error instanceof InvalidRecordException;
    }

    private static void warn(Row row, Throwable error) {
        LOG.atWarn()
                .addKeyValue("outboxId", row.id())
                .addKeyValue("topic", row.topic())
                .addKeyValue("eventId", row.eventId())
                .addKeyValue("exceptionType", error.getClass().getName())
                .log("outbox row not published: id={} topic={} eventId={}", row.id(), row.topic(), row.eventId());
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
                } catch (PublishException e) {
                    // Back off only when nothing moved; the failed rows are cooling down.
                    failures = e.published() > 0 ? 0 : failures + 1;
                    wait = failures == 0 ? Duration.ZERO : backoff(failures);
                } catch (RuntimeException | Error e) {
                    // The thread must survive an Error too: a dead relay would look running.
                    failures++;
                    wait = backoff(failures);
                    LOG.atError()
                            .addKeyValue("exceptionType", e.getClass().getName())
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
