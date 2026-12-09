package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.RefundStatus;
import java.util.UUID;

/**
 * A refund with what the worker and the transitions guard on. {@code version} is the optimistic guard of every
 * status update. {@code providerPaymentId}, {@code correlationId} and {@code traceId} come from the payment row.
 */
public record RefundWork(UUID refundId, UUID paymentId, UUID bookingId, String reference, RefundStatus status,
                         long amountPaise, long reservedPaise, UUID providerRefundId, long version, int retryCount,
                         int answeredAttempts, UUID providerPaymentId, String correlationId, String traceId) {
}
