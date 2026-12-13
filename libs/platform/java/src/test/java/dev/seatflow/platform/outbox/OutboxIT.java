package dev.seatflow.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.events.Actor;
import dev.seatflow.events.Envelope;
import dev.seatflow.events.EnvelopeValidator;
import dev.seatflow.platform.testsupport.MessagingSupport;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

class OutboxIT {

    private static final PostgreSQLContainer POSTGRES = MessagingSupport.postgres();
    private static ConfigurableApplicationContext app;
    private static OutboxWriter writer;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        MessagingSupport.createSchema(POSTGRES);
        app = MessagingSupport.start(POSTGRES, List.of(), "seatflow.outbox.relay.enabled=false");
        writer = app.getBean(OutboxWriter.class);
        jdbc = app.getBean(JdbcTemplate.class);
        tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
    }

    @AfterAll
    static void stop() {
        app.close();
        POSTGRES.stop();
    }

    @BeforeEach
    void clean() {
        MessagingSupport.truncate(jdbc);
        MDC.clear();
    }

    private static EventDraft draft(String aggregateId, String payload) {
        return new EventDraft("BookingConfirmed", aggregateId, new Actor("system", "system"), "cause-1", payload);
    }

    private static EventDraft draft(String aggregateId) {
        return draft(aggregateId, "{\"bookingId\":\"" + aggregateId + "\"}");
    }

    private static UUID add(EventDraft draft) {
        return tx.execute(status -> writer.add(draft, "booking.events", draft.aggregateId()));
    }

    private static Map<String, Object> onlyRow() {
        return jdbc.queryForMap("SELECT event_id, topic, key, aggregate_id, aggregate_seq, body::text AS body, "
                + "published_at FROM outbox");
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    @Test
    void writesAValidEnvelopeWithTheIdsOfTheCurrentRequest() {
        MDC.put("correlationId", "corr-42");
        MDC.put("traceId", "4bf92f3577b34da6a3ce929d0e0e4736");

        UUID id = add(draft("bk-1"));

        Map<String, Object> row = onlyRow();
        assertThat(row.get("event_id")).isEqualTo(id);
        assertThat(row.get("topic")).isEqualTo("booking.events");
        assertThat(row.get("key")).isEqualTo("bk-1");
        assertThat(row.get("published_at")).isNull();
        Envelope envelope = EnvelopeValidator.parse((String) row.get("body"));
        assertThat(envelope.eventId()).isEqualTo(id.toString());
        assertThat(envelope.type()).isEqualTo("BookingConfirmed");
        assertThat(envelope.version()).isEqualTo(1);
        assertThat(envelope.producer()).isEqualTo("booking-service");
        assertThat(envelope.aggregateId()).isEqualTo("bk-1");
        assertThat(envelope.aggregateSeq()).isEqualTo(1);
        assertThat(envelope.correlationId()).isEqualTo("corr-42");
        assertThat(envelope.causationId()).isEqualTo("cause-1");
        assertThat(envelope.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(envelope.payload().get("bookingId").asText()).isEqualTo("bk-1");
    }

    @Test
    void storesTheTraceparentOfTheSpanThatOwnsTheEvent() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        var span = SpanContext.create(traceId, "00f067aa0ba902b7", TraceFlags.getSampled(), TraceState.getDefault());
        MDC.put("traceId", traceId);
        try (Scope ignored = Span.wrap(span).makeCurrent()) {
            add(draft("bk-traced"));
        }
        add(draft("bk-untraced"));

        String sql = "SELECT traceparent FROM outbox WHERE aggregate_id = ?";
        assertThat(jdbc.queryForObject(sql, String.class, "bk-traced"))
                .isEqualTo("00-" + traceId + "-00f067aa0ba902b7-01");
        assertThat(jdbc.queryForObject(sql, String.class, "bk-untraced")).isNull();
    }

    @Test
    void generatesTheIdsOutsideARequestAndDefaultsTheCausation() {
        add(new EventDraft("BookingConfirmed", "bk-2", new Actor("system", "system"), null,
                "{\"bookingId\":\"bk-2\"}"));
        Envelope envelope = EnvelopeValidator.parse((String) onlyRow().get("body"));
        assertThat(envelope.traceId()).matches("[0-9a-f]{32}");
        assertThat(envelope.correlationId()).isNotBlank();
        assertThat(envelope.causationId()).isEqualTo(envelope.correlationId());
    }

    @Test
    void aRollbackLeavesNoRowAndNoGap() {
        tx.executeWithoutResult(status -> {
            writer.add(draft("bk-3"), "booking.events", "bk-3");
            status.setRollbackOnly();
        });
        assertThat(count("outbox")).isZero();
        assertThat(count("aggregate_seq")).isZero();

        add(draft("bk-3"));
        assertThat(onlyRow().get("aggregate_seq")).isEqualTo(1L);
    }

    @Test
    void concurrentWritersOfOneAggregateGetGaplessIncreasingSequences() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < 160; i++) {
                int n = i;
                writes.add(pool.submit(() -> tx.executeWithoutResult(status -> {
                    writer.add(draft("bk-hot"), "booking.events", "bk-hot");
                    if (n % 4 == 0) {
                        status.setRollbackOnly();
                    }
                })));
            }
            for (Future<?> write : writes) {
                write.get();
            }
        }
        // In insert (id) order, which for one aggregate is the lock and commit order.
        assertThat(jdbc.queryForList("SELECT aggregate_seq FROM outbox ORDER BY id", Long.class))
                .containsExactlyElementsOf(LongStream.rangeClosed(1, 120).boxed().toList());
    }

    @Test
    void addOutsideATransactionFails() {
        assertThatThrownBy(() -> writer.add(draft("bk-4"), "booking.events", "bk-4"))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(count("outbox")).isZero();
        assertThat(count("aggregate_seq")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}", "{\"bookingId\":5}", "[]", "not json", "{\"bookingId\":\"b\"} trailing",
        "{\"bookingId\":\"b\\n\"}"
    })
    void anInvalidPayloadWritesNothing(String payload) {
        assertThatThrownBy(() -> add(draft("bk-5", payload))).isInstanceOf(IllegalArgumentException.class);
        assertThat(count("outbox")).isZero();
        assertThat(count("aggregate_seq")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"bookingId\":\"bk-6\",\"cardNumber\":\"4111111111111111\"}",
        "{\"bookingId\":\"bk-6\",\"card_number\":\"4111111111111111\"}",
        "{\"bookingId\":\"bk-6\",\"CVV\":\"4111111111111111\"}",
        "{\"bookingId\":\"bk-6\",\"payment\":{\"Pan\":\"4111111111111111\"}}",
        "{\"bookingId\":\"bk-6\",\"items\":[{\"x\":{\"cvc\":\"4111111111111111\"}}]}"
    })
    void cardDataWritesNothingAndIsNotEchoed(String payload) {
        assertThatThrownBy(() -> add(draft("bk-6", payload)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("4111111111111111");
        assertThat(count("outbox")).isZero();
        assertThat(count("aggregate_seq")).isZero();
    }

    @Test
    void anInvalidEnvelopeOrTargetWritesNothing() {
        var badRole = new EventDraft("BookingConfirmed", "bk-7", new Actor("x", "service"), null,
                "{\"bookingId\":\"bk-7\"}");
        assertThatThrownBy(() -> add(badRole)).isInstanceOf(IllegalArgumentException.class);
        var unknownType = new EventDraft("Nope", "bk-7", new Actor("x", "system"), null, "{}");
        assertThatThrownBy(() -> add(unknownType)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tx.execute(s -> writer.add(draft("bk-7"), "", "bk-7")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tx.execute(s -> writer.add(draft("bk-7"), "booking.events", "")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(count("outbox")).isZero();
        assertThat(count("aggregate_seq")).isZero();
    }
}
