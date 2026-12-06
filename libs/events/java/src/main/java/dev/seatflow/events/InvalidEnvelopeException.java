package dev.seatflow.events;

import java.util.List;

/** Thrown by {@link EnvelopeValidator#parse(String)} when the JSON violates the envelope schema. */
public class InvalidEnvelopeException extends IllegalArgumentException {
    private final List<String> errors;

    public InvalidEnvelopeException(List<String> errors) {
        super("invalid event envelope: " + String.join("; ", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() {
        return errors;
    }
}
