package dev.seatflow.booking.domain;

/** The rows of the trigger x state grid of RFC 0002 section 5.1, in grid order. */
public enum Trigger {
    /** reserve start */ RESERVE_START,
    /** reserve 200 */ RESERVE_OK,
    /** reserve rejected / deadline */ RESERVE_REJECTED,
    /** pay (API) */ PAY,
    /** PaymentSettled that matches */ SETTLED_MATCH,
    /** PaymentMismatched, or PaymentSettled mismatched or refundForced */ SETTLED_BAD,
    /** PaymentFailed / create rejected */ PAYMENT_FAILED,
    /** PaymentOutcomeUnknown */ OUTCOME_UNKNOWN,
    /** flag-lead timer */ FLAG_LEAD,
    /** unknown deadline */ UNKNOWN_DEADLINE,
    /** unpaid-expiry timer */ UNPAID_EXPIRY,
    /** SeatsExpired */ SEATS_EXPIRED,
    /** confirm 200 / SeatsConfirmed */ CONFIRM_OK,
    /** confirm RESERVATION_LOST */ RESERVATION_LOST,
    /** customer cancel (API) */ CUSTOMER_CANCEL,
    /** release 200 / SeatsReleased */ RELEASED,
    /** RefundCreated */ REFUND_CREATED,
    /** RefundSettled */ REFUND_SETTLED,
    /** RefundUnknown, RefundFailedEscalated, RefundRetried, RefundRejected */ REFUND_OTHER,
    /** the booking's show was cancelled */ SHOW_CANCELLED
}
