package dev.seatflow.notification;

/** Booking gave no usable answer. The message is a code: it never quotes a request or a body. */
public class BookingUnavailableException extends RuntimeException {

    public BookingUnavailableException(String code) {
        super(code);
    }
}
