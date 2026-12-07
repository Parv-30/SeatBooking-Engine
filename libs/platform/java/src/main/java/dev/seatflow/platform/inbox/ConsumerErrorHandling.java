package dev.seatflow.platform.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer.HeaderNames.HeadersToAdd;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.kafka.support.KafkaUtils;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * The listener error rules of RFC 0002 section 10. Anything not known to be hopeless (database,
 * broker, lock, timeout, and also our own bugs) is retried without limit with the offset
 * uncommitted. Only invalid messages (no retry) and {@link ImpossibleEventException} (three
 * attempts) go to {@code <group>.dlq} with the original bytes, and are then committed.
 */
final class ConsumerErrorHandling {

    private static final Logger LOG = LoggerFactory.getLogger(ConsumerErrorHandling.class);
    private static final int STALL_ATTEMPTS = 5;
    private static final ObjectMapper JSON = new ObjectMapper();

    private ConsumerErrorHandling() {}

    static BackOff transientBackOff(Duration initial, Duration max) {
        var backOff = new ExponentialBackOff(initial.toMillis(), 2.0);
        backOff.setMaxInterval(max.toMillis());
        // Spring scales the jitter with the interval, so this is +-25% at every step (RFC 0002 6.7).
        backOff.setJitter(initial.toMillis() / 4);
        return backOff;
    }

    static DefaultErrorHandler errorHandler(
            KafkaOperations<?, ?> deadLetters, Duration initial, Duration max, Duration impossibleInterval) {
        var recoverer = new DeadLetterPublishingRecoverer(deadLetters,
                (record, error) -> new TopicPartition(group(error) + ".dlq", -1));
        // Messages and stack traces can quote the payload.
        recoverer.excludeHeader(HeadersToAdd.EX_MSG, HeadersToAdd.EX_STACKTRACE);
        recoverer.addHeadersFunction((record, error) -> eventIdHeader(record));
        recoverer.setWaitForSendResultTimeout(Duration.ofSeconds(15));
        recoverer.setFailIfSendResultIsError(true);

        var handler = new DefaultErrorHandler(recoverer, transientBackOff(initial, max));
        // Replaces Spring Kafka's own list of "fatal" exceptions: only this one skips the retries.
        // EventReader raises it for incoming bytes; an invalid outgoing event is our bug and is retried.
        handler.setClassifications(Map.of(InvalidMessageException.class, false), true);
        handler.setBackOffFunction((record, error) ->
                causedBy(error, ImpossibleEventException.class)
                        ? new FixedBackOff(impossibleInterval.toMillis(), 2)
                        : null);
        // The framework would log exception messages; the listener below logs types only.
        handler.setLogLevel(KafkaException.Level.DEBUG);
        handler.setRetryListeners(new RetryListener() {
            @Override
            public void failedDelivery(ConsumerRecord<?, ?> record, Exception error, int attempt) {
                (attempt >= STALL_ATTEMPTS ? LOG.atError() : LOG.atWarn())
                        .addKeyValue("topic", record.topic())
                        .addKeyValue("partition", record.partition())
                        .addKeyValue("offset", record.offset())
                        .addKeyValue("attempt", attempt)
                        .addKeyValue("exceptionType", rootType(error))
                        .log(attempt >= STALL_ATTEMPTS ? "consumer stalled" : "message processing failed");
            }

            @Override
            public void recovered(ConsumerRecord<?, ?> record, Exception error) {
                LOG.atError()
                        .addKeyValue("topic", record.topic())
                        .addKeyValue("partition", record.partition())
                        .addKeyValue("offset", record.offset())
                        .addKeyValue("exceptionType", rootType(error))
                        .log("message dead-lettered");
            }
        });
        return handler;
    }

    private static String group(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ListenerExecutionFailedException failed && failed.getGroupId() != null) {
                return failed.getGroupId();
            }
        }
        String group = KafkaUtils.getConsumerGroupId();
        if (group == null) {
            throw new IllegalStateException("no consumer group: cannot choose a dead-letter topic");
        }
        return group;
    }

    /** Adds the eventId header when the producer sent none and the body still shows one. */
    private static Headers eventIdHeader(ConsumerRecord<?, ?> record) {
        var headers = new RecordHeaders();
        if (record.headers().lastHeader("eventId") != null || !(record.value() instanceof byte[] value)) {
            return headers;
        }
        try {
            JsonNode id = JSON.readTree(value);
            if (id != null && id.path("eventId").isTextual()) {
                headers.add("eventId", id.path("eventId").asText().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // Not JSON: there is no id to copy.
        }
        return headers;
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

    private static String rootType(Throwable error) {
        Throwable t = error;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getClass().getName();
    }
}
