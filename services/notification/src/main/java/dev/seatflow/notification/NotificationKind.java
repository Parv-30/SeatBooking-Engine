package dev.seatflow.notification;

import java.util.Map;

/** The mails there are (one per booking and kind) and the events that ask for them (RFC 0002 section 10). */
public enum NotificationKind {
    CONFIRMED, FAILED, EXPIRED, COMPENSATING, CANCELLED, REFUNDED, REFUND_SETTLED;

    static final Map<String, NotificationKind> BY_EVENT = Map.of(
            "BookingConfirmed", CONFIRMED,
            "BookingFailed", FAILED,
            "BookingExpired", EXPIRED,
            "BookingCompensating", COMPENSATING,
            "BookingCancelled", CANCELLED,
            "BookingRefunded", REFUNDED,
            "RefundSettled", REFUND_SETTLED);
}
