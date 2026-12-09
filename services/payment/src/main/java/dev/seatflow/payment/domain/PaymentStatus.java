package dev.seatflow.payment.domain;

/** RFC 0002 section 5.2. UNKNOWN (uncertain) is never the same as FAILED (definitive). */
public enum PaymentStatus { INITIATED, CAPTURE_PENDING, UNKNOWN, CAPTURED, SETTLED, FAILED }
