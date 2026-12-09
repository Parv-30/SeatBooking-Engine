package dev.seatflow.booking.seat;

/** Seat's answer to {@code ConfirmSeats} (RFC 0002 section 6.6): RETRY never compensates, Seat may have committed. */
public enum ConfirmResult {
    CONFIRMED, LOST, RETRY, BUG
}
