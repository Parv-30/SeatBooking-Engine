package dev.seatflow.platform.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.backoff.BackOffExecution;

class EventReaderTest {

    private static final Set<String> HANDLED = Set.of("BookingConfirmed");
    private static final String ID = "3f0e8a52-6b1c-4c1e-9a1e-0b7a4f3c2d10";

    static String event(String eventId, String type, int version, String payload) {
        return """
                {"eventId":"%s","type":"%s","version":%d,"producer":"booking-service",
                 "occurredAt":"2026-12-07T10:00:00Z","aggregateId":"bk-1","aggregateSeq":1,
                 "actor":{"id":"system","role":"system"},"correlationId":"corr-1","causationId":"cause-1",
                 "traceId":"4bf92f3577b34da6a3ce929d0e0e4736","payload":%s}"""
                .formatted(eventId, type, version, payload);
    }

    private static java.util.Optional<InboundEvent> read(String json) {
        return EventReader.read(json == null ? null : json.getBytes(StandardCharsets.UTF_8), HANDLED);
    }

    @Test
    void readsAHandledEvent() {
        InboundEvent event = read(event(ID, "BookingConfirmed", 1, "{\"bookingId\":\"bk-1\"}")).orElseThrow();
        assertThat(event.eventId()).hasToString(ID);
        assertThat(event.envelope().correlationId()).isEqualTo("corr-1");
        assertThat(event.envelope().payload().get("bookingId").asText()).isEqualTo("bk-1");
    }

    @Test
    void ignoresATypeTheConsumerDoesNotHandle() {
        assertThat(read(event(ID, "BookingCreated", 7, "{}"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-uuid", "", ID + "\\n", "1-2-3-4-5"})
    void anUnparsableEventIdIsInvalid(String eventId) {
        assertThatThrownBy(() -> read(event(eventId, "BookingConfirmed", 1, "{\"bookingId\":\"bk-1\"}")))
                .isInstanceOf(InvalidMessageException.class);
    }

    @Test
    void badJsonBadEnvelopeUnknownVersionAndBadPayloadAreInvalid() {
        for (String json : new String[] {
            null, "", "nonsense", "{}", "[1]",
            event(ID, "BookingConfirmed", 2, "{\"bookingId\":\"bk-1\"}"),
            event(ID, "BookingConfirmed", 1, "{}")
        }) {
            assertThatThrownBy(() -> read(json)).as(String.valueOf(json))
                    .isInstanceOf(InvalidMessageException.class);
        }
    }

    /** A programming error must not send good events to the dead-letter topic. */
    @Test
    void aHandledTypeWithoutASchemaIsNotAnInvalidMessage() {
        byte[] json = event(ID, "NoSchema", 1, "{}").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> EventReader.read(json, Set.of("NoSchema")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void transientRetriesNeverStopAndAreCappedAtTheMaximum() {
        BackOffExecution execution = ConsumerErrorHandling
                .transientBackOff(Duration.ofMillis(500), Duration.ofSeconds(30)).start();
        long last = 0;
        for (int i = 0; i < 10_000; i++) {
            last = execution.nextBackOff();
            assertThat(last).isBetween(1L, 30_000L);
        }
        assertThat(last).isGreaterThan(20_000L);
    }
}
