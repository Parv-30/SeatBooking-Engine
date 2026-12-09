package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * A payment with the columns the worker and the transitions guard on. {@code version} is the optimistic guard of
 * every status update. The card token is deliberately not part of it.
 */
public record PaymentWork(PaymentRow row, long version, UUID providerPaymentId, Instant capturedAt, int retryCount,
                          String correlationId, String traceId) {

    public UUID paymentId() {
        return row.paymentId();
    }

    public UUID bookingId() {
        return row.bookingId();
    }

    public PaymentStatus status() {
        return row.status();
    }
}
