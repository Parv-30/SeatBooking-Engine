package dev.seatflow.payment.store;

import java.util.UUID;

public record RefundRow(UUID refundId, String status, long amountPaise) {
}
