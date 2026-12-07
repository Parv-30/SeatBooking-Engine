package dev.seatflow.platform.inbox;

/** A message that no retry can fix (envelope, schema, version): dead-lettered at once. */
public class InvalidMessageException extends RuntimeException {

    public InvalidMessageException(String message) {
        super(message);
    }
}
