package dev.seatflow.booking.payment;

/** Payment could not give an answer we can use: unreachable, slow, refused, or not what the contract says. */
public class PaymentUnavailableException extends RuntimeException {

    public PaymentUnavailableException(String reason) {
        super(reason);
    }

    public PaymentUnavailableException(String reason, Throwable cause) {
        super(reason, cause);
    }
}
