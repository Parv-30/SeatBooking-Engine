package dev.seatflow.booking.cancel;

/**
 * What a cancellation would return at one moment (RFC 0002 7.1). Money is integer paise;
 * {@code refundPaise + feePaise} is the amount paid. {@code reason} is null when {@code cancellable}, otherwise
 * {@code TOO_LATE} (the slab pays nothing) or {@code NOTHING_TO_REFUND} (the share rounds down to zero).
 */
public record Quote(int percent, long refundPaise, long feePaise, boolean cancellable, String reason) {
}
