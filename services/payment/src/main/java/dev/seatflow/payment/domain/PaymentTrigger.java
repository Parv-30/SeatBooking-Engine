package dev.seatflow.payment.domain;

/** The rows of the RFC 0002 section 5.2 grid. */
public enum PaymentTrigger {
    WORKER_TICK, ANSWER_SUCCEEDED, ANSWER_PROCESSING,
    /** timeout, 5xx or any other answer outside the closed lists */
    ANSWER_UNCERTAIN,
    /** an answer or webhook in the closed "no money moved" list */
    ANSWER_NO_MONEY,
    POSTED_MATCHED, POSTED_WRONG_AMOUNT, POSTED_OTHER_MISMATCH,
    /** webhook payment.attention */
    ATTENTION,
    BOOKING_COMPENSATING,
    /** BookingExpired or BookingFailed */
    BOOKING_ENDED,
    REFUND_REQUESTED
}
