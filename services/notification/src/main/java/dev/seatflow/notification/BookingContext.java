package dev.seatflow.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Booking's answer for one mail. The show's names are null for a booking made before Booking recorded them. The name, address and ticket tokens are never stored here and never part of
 * {@code toString}.
 */
public record BookingContext(UUID bookingId, String status, String contactName, String contactEmail, String showId,
        Instant showStartsAt, String venueTz, String movieTitle, String venueName, String screenName, List<Seat> seats,
        long amountPaise, Long refundPaise, Long feePaise, boolean showCancelled,
        List<Ticket> tickets) {

    public record Seat(String seatId, String tier) {
    }

    public record Ticket(UUID ticketId, String seatId, String token) {
        @Override
        public String toString() {
            return "Ticket[ticketId=" + ticketId + ", seatId=" + seatId + "]";
        }
    }

    @Override
    public String toString() {
        return "BookingContext[bookingId=" + bookingId + ", status=" + status + "]";
    }
}
