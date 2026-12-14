package dev.seatflow.events;

import static java.util.Map.entry;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.ValidationMessage;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Validates event payloads against schema/payloads/*.json, the Java mirror of
 * libs/events/payload.go. Thread-safe.
 */
public final class PayloadValidator {

    /** Event type to payload schema file; must list the same entries as payload.go. */
    static final Map<String, String> SCHEMA_FILES = Map.ofEntries(
            entry("ShowUpserted", "catalog.show-upserted.v1.json"),
            entry("ShowCancelled", "catalog.show-cancelled.v1.json"),
            entry("SeatHeld", "seat.seat-held.v1.json"),
            entry("SeatHoldReleased", "seat.seat-hold-released.v1.json"),
            entry("SeatsReserved", "seat.seats-reserved.v1.json"),
            entry("SeatsConfirmed", "seat.seats-confirmed.v1.json"),
            entry("SeatsReleased", "seat.seats-released.v1.json"),
            entry("SeatsExpired", "seat.seats-expired.v1.json"),
            entry("PaymentUnknown", "booking.payment-unknown.v1.json"),
            entry("PaymentResolved", "booking.payment-resolved.v1.json"),
            entry("BookingConfirmed", "booking.booking-confirmed.v1.json"),
            entry("BookingFailed", "booking.booking-failed.v1.json"),
            entry("BookingCreated", "booking.booking-created.v1.json"),
            entry("BookingAwaitingPayment", "booking.booking-awaiting-payment.v1.json"),
            entry("PaymentRequested", "booking.payment-requested.v1.json"),
            entry("TicketsIssued", "booking.tickets-issued.v1.json"),
            entry("BookingExpired", "booking.booking-expired.v1.json"),
            entry("BookingCompensating", "booking.booking-compensating.v1.json"),
            entry("CancellationDecided", "booking.cancellation-decided.v1.json"),
            entry("RefundRequested", "booking.refund-requested.v1.json"),
            entry("BookingCancelled", "booking.booking-cancelled.v1.json"),
            entry("BookingRefunded", "booking.booking-refunded.v1.json"),
            entry("PaymentInitiated", "payment.payment-initiated.v1.json"),
            entry("PaymentCaptured", "payment.payment-captured.v1.json"),
            entry("PaymentOutcomeUnknown", "payment.payment-outcome-unknown.v1.json"),
            entry("LedgerTransactionPosted", "payment.ledger-transaction-posted.v1.json"),
            entry("PaymentSettled", "payment.payment-settled.v1.json"),
            entry("PaymentMismatched", "payment.payment-mismatched.v1.json"),
            entry("PaymentFailed", "payment.payment-failed.v1.json"),
            entry("RefundCreated", "payment.refund-created.v1.json"),
            entry("RefundUnknown", "payment.refund-unknown.v1.json"),
            entry("RefundRetried", "payment.refund-retried.v1.json"),
            entry("RefundSettled", "payment.refund-settled.v1.json"),
            entry("RefundFailedEscalated", "payment.refund-failed-escalated.v1.json"),
            entry("RefundRejected", "payment.refund-rejected.v1.json"),
            entry("RefundPolicyPublished", "payment.refund-policy-published.v1.json"),
            entry("PaymentVoidRetried", "payment.payment-void-retried.v1.json"),
            entry("AdminActionDenied", "admin.admin-action-denied.v1.json"),
            entry("AdminActionFailed", "admin.admin-action-failed.v1.json"),
            entry("AdminViewed", "admin.admin-viewed.v1.json"));

    // Compiled at class load: a missing or broken schema file fails at once, not on first use.
    private static final Map<String, JsonSchema> SCHEMAS = SCHEMA_FILES.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> Schemas.load("/schema/payloads/" + e.getValue())));

    private PayloadValidator() {}

    /** Whether a payload schema exists for the event type. */
    public static boolean isRegistered(String eventType) {
        return eventType != null && SCHEMAS.containsKey(eventType);
    }

    /**
     * Returns the validation errors; an empty list means the payload is valid for the event type.
     * An unregistered event type or a missing payload is an error.
     */
    public static List<String> validate(String eventType, JsonNode payload) {
        JsonSchema schema = eventType == null ? null : SCHEMAS.get(eventType);
        if (schema == null) {
            return List.of("no payload schema registered for event type " + eventType);
        }
        if (payload == null) {
            return List.of("payload is missing");
        }
        return schema.validate(payload).stream().map(ValidationMessage::getMessage).sorted().toList();
    }
}
