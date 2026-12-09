package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

/** A payment as the callers need it. The card token is deliberately not part of it. */
public record PaymentRow(UUID paymentId, UUID bookingId, String userId, PaymentStatus status, long amountPaise,
                         Instant payBy, String failureCode, UUID ledgerTxnId, Long postedPaise,
                         String postedCurrency, boolean refundOnSettle, String escalationReason, long refundedPaise,
                         long refundReservedPaise) {
}
