package dev.seatflow.payment.domain;

/**
 * Facts for RFC 0002 5.3 guards.
 *
 * @param graceElapsed the 5 s grace after PENDING has passed
 */
public record RefundContext(boolean graceElapsed) {

    public static final RefundContext NORMAL = new RefundContext(false);
}
