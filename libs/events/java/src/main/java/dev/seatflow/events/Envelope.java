package dev.seatflow.events;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

/** Versioned wrapper carried by every Kafka event. Mirrors schema/envelope.v1.json. */
public record Envelope(
        String eventId,
        String type,
        int version,
        String producer,
        Instant occurredAt,
        String aggregateId,
        long aggregateSeq,
        Actor actor,
        String correlationId,
        String causationId,
        String traceId,
        JsonNode payload) {}
