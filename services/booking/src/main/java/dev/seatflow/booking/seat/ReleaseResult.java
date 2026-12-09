package dev.seatflow.booking.seat;

/** Seat's answer to a release (RFC 0002 section 7.2). STALE is never success: Booking holds wrong versions. */
public enum ReleaseResult {
    RELEASED, STALE, BUG, RETRY
}
