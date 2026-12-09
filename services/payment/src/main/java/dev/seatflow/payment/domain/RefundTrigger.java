package dev.seatflow.payment.domain;

/** The rows of the RFC 0002 section 5.3 grid. */
public enum RefundTrigger {
    WORKER_TICK,
    /** provider answered processing or succeeded */
    ANSWER_ACCEPTED,
    /** transient answer or timeout */
    ANSWER_TRANSIENT,
    /** webhook or query shows it posted, matched */
    POSTED_MATCHED,
    MISMATCH,
    /** failed, attention, permanent answer, attempts exhausted */
    FAILED_OR_PERMANENT,
    ADMIN_RETRY,
    DUPLICATE_REQUEST
}
