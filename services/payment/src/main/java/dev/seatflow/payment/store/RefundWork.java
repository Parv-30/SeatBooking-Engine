package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.RefundStatus;
import java.util.UUID;

/**
 * A refund with what the worker and the transitions guard on. {@code version} is the optimistic guard of every
 * status update. {@code providerPaymentId}, {@code correlationId} and {@code traceId} come from the payment row.
 * {@code retryProviderKey} is the admin key of an R7 retry whose provider call is not yet known to have been answered;
 * {@code notVisibleCount} counts queries that found nothing for a PENDING refund.
 */
public record RefundWork(UUID refundId, UUID paymentId, UUID bookingId, String reference, RefundStatus status,
                         long amountPaise, long reservedPaise, UUID providerRefundId, long version, int retryCount,
                         int answeredAttempts, UUID providerPaymentId, String correlationId, String traceId,
                         String retryProviderKey, int notVisibleCount) {
}
