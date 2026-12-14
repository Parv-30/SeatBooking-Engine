package dev.seatflow.booking.store;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A read of one booking for the owner's views. {@code refundPaise} and {@code feePaise} come from the
 * {@code cancellation} document once a cancel decision wrote them, otherwise they are null. No contact details, no card token; only whether a
 * payment was requested ({@code payment_requested_at IS NOT NULL}). {@code showCancelled}: the show is in
 * {@code cancelled_show}.
 */
public record BookingDetail(UUID bookingId, String userId, String status, String statusReason, String showId,
        Instant showStartsAt, List<SeatLine> seats, long amountPaise, String currency, Instant reservedUntil,
        Instant payBy, String refundStatus, Long refundPaise, Long feePaise,
        boolean paymentRequested, boolean showCancelled) {
}
