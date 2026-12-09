package dev.seatflow.payment.api;

import dev.seatflow.payment.domain.PaymentStatus;
import java.util.UUID;

/** The by-booking answer for the Booking service. {@code refundForced} is {@code refund_on_settle}. */
public record PaymentDetail(UUID paymentId, UUID bookingId, PaymentStatus status, long amountPaise, String currency,
                            UUID ledgerTransactionId, String failureCode, String escalationReason, Long postedPaise,
                            String postedCurrency, boolean refundForced, RefundSummary refund) {

    public record RefundSummary(UUID refundId, String status, long amountPaise) {
    }
}
