package dev.seatflow.payment.domain;

/** RFC 0002 section 5.3. */
public enum RefundStatus { REQUESTED, PENDING, UNKNOWN, SETTLED, FAILED_ESCALATED }
