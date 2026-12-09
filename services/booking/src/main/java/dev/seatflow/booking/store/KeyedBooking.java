package dev.seatflow.booking.store;

import java.util.UUID;

/** The booking an idempotency key already made, with the hash of the request that made it. */
public record KeyedBooking(UUID bookingId, String requestHash) {
}
