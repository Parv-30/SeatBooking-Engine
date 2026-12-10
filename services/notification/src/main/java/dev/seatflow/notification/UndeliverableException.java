package dev.seatflow.notification;

/** The booking has no address a mail can safely go to. Carries no part of the address. */
public class UndeliverableException extends RuntimeException {

    public UndeliverableException() {
        super("no usable recipient address");
    }
}
