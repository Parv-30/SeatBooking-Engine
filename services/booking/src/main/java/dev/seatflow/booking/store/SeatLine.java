package dev.seatflow.booking.store;

/** One seat of a booking with the tier and price it was sold at. */
public record SeatLine(String seatId, String tier, long pricePaise) {
}
