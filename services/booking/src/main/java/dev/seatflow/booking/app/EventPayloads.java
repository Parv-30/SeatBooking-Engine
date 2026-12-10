package dev.seatflow.booking.app;

import com.fasterxml.jackson.databind.JsonNode;
import dev.seatflow.platform.inbox.InvalidMessageException;
import java.util.UUID;

/** Typed reads of a payload that already passed its schema; what the schema cannot say is an invalid message. */
final class EventPayloads {

    private EventPayloads() {
    }

    static UUID uuid(JsonNode payload, String field) {
        try {
            return UUID.fromString(payload.path(field).asText());
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException(field + " is not a UUID");
        }
    }

    static long number(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new InvalidMessageException(field + " is not a 64-bit integer");
        }
        return value.asLong();
    }
}
