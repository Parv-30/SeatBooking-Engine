package dev.seatflow.platform.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.seatflow.events.Envelope;
import dev.seatflow.events.EnvelopeValidator;
import dev.seatflow.events.InvalidEnvelopeException;
import dev.seatflow.events.PayloadValidator;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.web.Ids;
import dev.seatflow.platform.web.Traces;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes an event into the outbox inside the caller's business transaction (project-rules.md invariant 7).
 *
 * <p>{@code aggregateSeq} comes from the {@code aggregate_seq} row of (producer, aggregateId), as in
 * services/seat/internal/outbox: it is gapless for committed events, and writers of one aggregate
 * serialise on that row until they commit. Call {@link #add} last in the transaction.
 */
public class OutboxWriter {

    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final JdbcTemplate jdbc;
    private final String producer;

    public OutboxWriter(JdbcTemplate jdbc, String producer) {
        if (producer == null || producer.isBlank()) {
            throw new IllegalArgumentException(
                    "set seatflow.messaging.producer or spring.application.name: events need a producer");
        }
        this.jdbc = jdbc;
        this.producer = producer;
    }

    /**
     * @return the eventId
     * @throws IllegalArgumentException for an invalid event; nothing is written, and the caller's
     *     transaction is marked for rollback
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID add(EventDraft draft, String topic, String key) {
        if (isBlank(topic) || isBlank(key) || isBlank(draft.aggregateId())) {
            throw new IllegalArgumentException("outbox: topic, partition key and aggregateId are required");
        }
        Objects.requireNonNull(draft.actor(), "outbox: actor is required");
        JsonNode payload = parse(draft.payload());
        SensitiveKeys.find(payload).ifPresent(name -> {
            throw new IllegalArgumentException("outbox: payload key not allowed in an event: " + name);
        });
        List<String> errors = PayloadValidator.validate(draft.type(), payload);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(
                    "outbox: invalid " + draft.type() + " payload: " + String.join("; ", errors));
        }

        UUID eventId = UUID.randomUUID();
        String correlationId = orElse(MDC.get(CorrelationFilter.CORRELATION_ID), Ids.correlationId());
        Envelope envelope = new Envelope(
                eventId.toString(),
                draft.type(),
                1,
                producer,
                Instant.now().truncatedTo(ChronoUnit.MICROS),
                draft.aggregateId(),
                0,
                draft.actor(),
                correlationId,
                orElse(draft.causationId(), correlationId),
                orElse(MDC.get(CorrelationFilter.TRACE_ID), Ids.traceId()),
                payload);
        // Everything is validated before the per-aggregate lock is taken.
        serialize(envelope);

        long seq = Objects.requireNonNull(jdbc.queryForObject(
                "INSERT INTO aggregate_seq (producer, aggregate_id, seq) VALUES (?, ?, 1) "
                        + "ON CONFLICT (producer, aggregate_id) DO UPDATE SET seq = aggregate_seq.seq + 1 "
                        + "RETURNING seq",
                Long.class, producer, draft.aggregateId()));
        String body = serialize(withSeq(envelope, seq));
        jdbc.update(
                "INSERT INTO outbox (event_id, topic, key, aggregate_id, aggregate_seq, body, traceparent) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)",
                eventId, topic, key, draft.aggregateId(), seq, body, Traces.traceparent(envelope.traceId()));
        return eventId;
    }

    private static JsonNode parse(String payload) {
        if (payload == null) {
            throw new IllegalArgumentException("outbox: payload is required");
        }
        try {
            return JSON.readTree(payload);
        } catch (JsonProcessingException e) {
            // Not chained: the parser's message quotes the input.
            throw new IllegalArgumentException("outbox: payload is not valid JSON");
        }
    }

    private static String serialize(Envelope envelope) {
        try {
            String json = JSON.writeValueAsString(envelope);
            List<String> errors = EnvelopeValidator.validate(json);
            if (!errors.isEmpty()) {
                throw new InvalidEnvelopeException(errors);
            }
            return json;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("outbox: cannot serialise the envelope", e);
        }
    }

    private static Envelope withSeq(Envelope e, long seq) {
        return new Envelope(e.eventId(), e.type(), e.version(), e.producer(), e.occurredAt(), e.aggregateId(),
                seq, e.actor(), e.correlationId(), e.causationId(), e.traceId(), e.payload());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }

    private static String orElse(String value, String fallback) {
        return isBlank(value) ? fallback : value;
    }
}
