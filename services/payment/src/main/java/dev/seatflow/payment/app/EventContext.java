package dev.seatflow.payment.app;

/** Where a change came from: the id of the inbound event, or null when the payment service itself acts (a sweep). */
public record EventContext(String causationId) {

    public static final EventContext NONE = new EventContext(null);
}
