package dev.seatflow.booking.store;

/**
 * What a mail needs beyond the booking view. The name and address are PII: only the notification context reads them,
 * and they are out of {@code toString}.
 */
public record Contact(String contactName, String contactEmail, String venueTz, String movieTitle, String venueName,
        String screenName) {

    @Override
    public String toString() {
        return "Contact[]";
    }
}
