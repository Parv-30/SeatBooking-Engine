package dev.seatflow.payment.api;

import dev.seatflow.payment.domain.PaymentStatus;
import java.util.UUID;

public record PaymentSummary(UUID paymentId, UUID bookingId, PaymentStatus status) {
}
