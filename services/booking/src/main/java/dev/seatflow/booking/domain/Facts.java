package dev.seatflow.booking.domain;

/**
 * The persisted facts a conditional grid cell depends on, so the machine never loses a guard:
 * {@code paymentRequested} is {@code payment_requested_at IS NOT NULL} (B9 or B12), {@code paymentSettled} is
 * {@code payment_settled_at IS NOT NULL} (B21). Time-based guards are the trigger's own business (the sweeper only
 * raises a timer trigger once its deadline passed).
 */
public record Facts(boolean paymentRequested, boolean paymentSettled) {

    public static final Facts NONE = new Facts(false, false);
}
