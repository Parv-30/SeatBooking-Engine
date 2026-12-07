package dev.seatflow.platform.inbox;

/**
 * A handler throws this for an event that should be impossible (RFC 0002 {@code !} cells): three
 * attempts, then the dead-letter topic. Every other failure is treated as transient.
 */
public class ImpossibleEventException extends RuntimeException {

    public ImpossibleEventException(String message) {
        super(message);
    }
}
