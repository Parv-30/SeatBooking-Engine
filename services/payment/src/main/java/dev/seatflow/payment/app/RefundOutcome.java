package dev.seatflow.payment.app;

/** CREATED: R1. EXISTS: the booking already has a refund. NOTHING: nothing is left to refund. REJECTED: R8, recorded and escalated. */
public enum RefundOutcome { CREATED, EXISTS, NOTHING, REJECTED }
