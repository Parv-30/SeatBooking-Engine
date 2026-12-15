package dev.seatflow.booking.api;

import dev.seatflow.booking.store.BookingDetail;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** What the owner sees of a booking. Amounts are integer paise; nothing here is PII or card data. */
public record BookingView(UUID bookingId, String status, String statusReason, String showId, Instant showStartsAt,
        List<Seat> seats, long amountPaise, String currency, Instant reservedUntil, Instant payBy, Refund refund,
        boolean paymentRequested, boolean showCancelled) {

    public record Seat(String seatId, String tier, long pricePaise) {
    }

    public record Refund(String status, Long amountPaise, Long feePaise) {
    }

    public static BookingView of(BookingDetail d) {
        Refund refund = d.refundStatus() == null ? null : new Refund(d.refundStatus(), d.refundPaise(), d.feePaise());
        return new BookingView(d.bookingId(), d.status(), d.statusReason(), d.showId(), d.showStartsAt(),
                d.seats().stream().map(s -> new Seat(s.seatId(), s.tier(), s.pricePaise())).toList(),
                d.amountPaise(), d.currency(), d.reservedUntil(), d.payBy(), refund, d.paymentRequested(),
                d.showCancelled());
    }
}
