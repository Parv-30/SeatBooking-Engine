package dev.seatflow.platform.inbox;

import dev.seatflow.events.Envelope;
import java.util.UUID;

/** A validated event; {@code eventId} is the parsed form of {@code envelope.eventId()}. */
public record InboundEvent(UUID eventId, Envelope envelope) {}
