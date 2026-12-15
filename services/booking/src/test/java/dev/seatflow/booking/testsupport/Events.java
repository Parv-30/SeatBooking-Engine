package dev.seatflow.booking.testsupport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.seatflow.events.Actor;
import dev.seatflow.events.Envelope;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * The events Booking consumes, in the field names their producers write: {@code PaymentEvents} of Payment and the
 * outbox events of the Go Seat service ({@code confirm.go}, {@code sweeper.go}, {@code release.go}). Every payload is
 * validated against its registered schema by the consumer under test.
 */
public final class Events {

    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private Events() {
    }

    public static ObjectNode object() {
        return JSON.createObjectNode();
    }

    /** One event as Kafka delivers it. */
    public static ConsumerRecord<String, byte[]> record(String topic, UUID eventId, String type, String aggregateId,
            ObjectNode payload) {
        try {
            String producer = topic.startsWith("seat") ? "seat-service"
                    : topic.startsWith("catalog") ? "catalog" : "payment-service";
            Envelope envelope = new Envelope(eventId.toString(), type, 1, producer, Instant.now(), aggregateId, 1,
                    new Actor(producer, "system"), "corr-" + eventId, "cause-" + eventId,
                    eventId.toString().replace("-", ""), payload);
            return new ConsumerRecord<>(topic, 0, 0L, aggregateId, JSON.writeValueAsBytes(envelope));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Catalog's {@code ShowCancelled}. */
    public static ConsumerRecord<String, byte[]> showCancelled(UUID eventId, String showId) {
        return record("catalog.events", eventId, "ShowCancelled", showId,
                object().put("showId", showId).put("showVersion", 2).put("reason", "VENUE_CANCELLED"));
    }

    private static ConsumerRecord<String, byte[]> payment(String type, UUID paymentId, ObjectNode payload) {
        return record("payment.events", UUID.randomUUID(), type, paymentId.toString(), payload);
    }

    private static ObjectNode ids(UUID bookingId, UUID paymentId) {
        return object().put("paymentId", paymentId.toString()).put("bookingId", bookingId.toString());
    }

    public static ConsumerRecord<String, byte[]> settled(UUID bookingId, UUID paymentId, long amountPaise,
            boolean refundForced) {
        return payment("PaymentSettled", paymentId, ids(bookingId, paymentId).put("amountPaise", amountPaise)
                .put("currency", "INR").put("ledgerTransactionId", UUID.randomUUID().toString())
                .put("refundForced", refundForced));
    }

    public static ConsumerRecord<String, byte[]> mismatched(UUID bookingId, UUID paymentId, long expectedPaise,
            long postedPaise, String postedCurrency) {
        return payment("PaymentMismatched", paymentId, ids(bookingId, paymentId).put("expectedPaise", expectedPaise)
                .put("expectedCurrency", "INR").put("postedPaise", postedPaise).put("postedCurrency", postedCurrency)
                .put("ledgerTransactionId", UUID.randomUUID().toString()));
    }

    public static ConsumerRecord<String, byte[]> failed(UUID bookingId, UUID paymentId, String failureCode) {
        return payment("PaymentFailed", paymentId, ids(bookingId, paymentId).put("failureCode", failureCode));
    }

    public static ConsumerRecord<String, byte[]> outcomeUnknown(UUID bookingId, UUID paymentId) {
        return payment("PaymentOutcomeUnknown", paymentId, ids(bookingId, paymentId));
    }

    /** {@code RefundCreated}, {@code RefundUnknown} or {@code RefundRetried}. */
    public static ConsumerRecord<String, byte[]> refund(String type, UUID bookingId, UUID paymentId, long amountPaise) {
        return payment(type, paymentId, ids(bookingId, paymentId).put("refundId", UUID.randomUUID().toString())
                .put("amountPaise", amountPaise));
    }

    public static ConsumerRecord<String, byte[]> refundSettled(UUID bookingId, UUID paymentId, long amountPaise) {
        return payment("RefundSettled", paymentId, ids(bookingId, paymentId)
                .put("refundId", UUID.randomUUID().toString()).put("amountPaise", amountPaise)
                .put("ledgerTransactionId", UUID.randomUUID().toString()));
    }

    public static ConsumerRecord<String, byte[]> refundEscalated(UUID bookingId, UUID paymentId) {
        return payment("RefundFailedEscalated", paymentId, ids(bookingId, paymentId)
                .put("refundId", UUID.randomUUID().toString()).put("reason", "ATTEMPTS_EXHAUSTED"));
    }

    public static ConsumerRecord<String, byte[]> refundRejected(UUID bookingId, UUID paymentId, long amountPaise) {
        return payment("RefundRejected", paymentId, ids(bookingId, paymentId)
                .put("refundId", UUID.randomUUID().toString()).put("reason", "REJECTED_CAP")
                .put("amountPaise", amountPaise));
    }

    private static ObjectNode seats(UUID bookingId, Map<String, Long> versions) {
        ObjectNode payload = object().put("bookingId", bookingId.toString()).put("showId", "show-1");
        var seats = payload.putArray("seats");
        versions.forEach((seat, version) -> seats.addObject().put("seatId", seat).put("ownershipVersion", version));
        return payload;
    }

    public static ConsumerRecord<String, byte[]> seatsConfirmed(UUID bookingId, Map<String, Long> versions) {
        return record("seat.events", UUID.randomUUID(), "SeatsConfirmed", "show-1", seats(bookingId, versions));
    }

    public static ConsumerRecord<String, byte[]> seatsExpired(UUID bookingId, Map<String, Long> versions) {
        return record("seat.events", UUID.randomUUID(), "SeatsExpired", "show-1",
                seats(bookingId, versions).put("reservedUntil", Instant.now().toString()));
    }

    public static ConsumerRecord<String, byte[]> seatsReleased(UUID bookingId, Map<String, Long> versions,
            String reason) {
        return record("seat.events", UUID.randomUUID(), "SeatsReleased", "show-1",
                seats(bookingId, versions).put("reason", reason));
    }
}
