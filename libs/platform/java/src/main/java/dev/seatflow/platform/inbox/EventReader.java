package dev.seatflow.platform.inbox;

import dev.seatflow.events.Envelope;
import dev.seatflow.events.EnvelopeValidator;
import dev.seatflow.events.InvalidEnvelopeException;
import dev.seatflow.events.PayloadValidator;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Turns record bytes into a validated event; the first thing every listener does. */
public final class EventReader {

    private EventReader() {}

    /**
     * @return empty for a type this consumer does not handle
     * @throws InvalidMessageException for a bad envelope or eventId, and for a handled type with an
     *     unknown version or an invalid payload
     */
    public static Optional<InboundEvent> read(byte[] value, Set<String> handledTypes) {
        if (value == null) {
            throw new InvalidMessageException("message has no value");
        }
        Envelope envelope;
        UUID eventId;
        try {
            envelope = EnvelopeValidator.parse(new String(value, StandardCharsets.UTF_8));
            eventId = UUID.fromString(envelope.eventId());
        } catch (InvalidEnvelopeException e) {
            throw new InvalidMessageException(e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException("eventId is not a UUID");
        }
        if (!handledTypes.contains(envelope.type())) {
            return Optional.empty();
        }
        if (envelope.version() != 1) {
            throw new InvalidMessageException("unknown version of " + envelope.type() + ": " + envelope.version());
        }
        if (!PayloadValidator.isRegistered(envelope.type())) {
            // A missing registration is our bug: retry (and alert) rather than discard good events.
            throw new IllegalStateException("no payload schema registered for " + envelope.type());
        }
        List<String> errors = PayloadValidator.validate(envelope.type(), envelope.payload());
        if (!errors.isEmpty()) {
            throw new InvalidMessageException("invalid " + envelope.type() + " payload: " + String.join("; ", errors));
        }
        return Optional.of(new InboundEvent(eventId, envelope));
    }
}
