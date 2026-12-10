package dev.seatflow.booking.store;

/** The recorded cancel decision of a booking (the {@code cancellation} document, written once by B17). */
public record Cancellation(String trigger, String idempotencyKey, int slabPercent, long refundPaise, long feePaise,
        String policyId) {
}
