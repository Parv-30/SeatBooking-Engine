package dev.seatflow.booking.payment;

import java.util.UUID;

/**
 * Payment's by-booking answer (its {@code PaymentDetail}). Statuses stay text, so a newer Payment cannot break the
 * read. {@code refundForced} is Payment's {@code refund_on_settle}.
 */
public record PaymentState(UUID paymentId, UUID bookingId, String status, long amountPaise, String currency,
        UUID ledgerTransactionId, String failureCode, String escalationReason, Long postedPaise, String postedCurrency,
        boolean refundForced, Refund refund) {

    public record Refund(UUID refundId, String status, long amountPaise) {
    }
}
