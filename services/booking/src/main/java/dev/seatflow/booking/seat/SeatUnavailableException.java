package dev.seatflow.booking.seat;

/** A Seat answer or failure the breaker must count (5xx, I/O, timeout); the client turns it into a retryable result. */
public final class SeatUnavailableException extends RuntimeException {

    public SeatUnavailableException(String message) {
        super(message, null, false, false);
    }
}
