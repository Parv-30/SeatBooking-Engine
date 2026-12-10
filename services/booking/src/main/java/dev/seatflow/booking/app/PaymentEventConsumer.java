package dev.seatflow.booking.app;

import com.fasterxml.jackson.databind.JsonNode;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.platform.inbox.EventReader;
import dev.seatflow.platform.inbox.InboundEvent;
import dev.seatflow.platform.inbox.InboxGuard;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumer group {@code booking-service-payment}: payment and refund results from Payment (RFC 0002 section 10). Every
 * other type on the topic is acknowledged and ignored. The inbox row and the booking change commit together (project-rules.md
 * invariant 8). Kafka order is never assumed: the booking grid decides what a late or early event means.
 */
@Component
public class PaymentEventConsumer {

    public static final String GROUP = "booking-service-payment";
    public static final String TOPIC = "payment.events";
    private static final Set<String> TYPES = Set.of("PaymentSettled", "PaymentMismatched", "PaymentFailed",
            "PaymentOutcomeUnknown", "RefundCreated", "RefundSettled", "RefundUnknown", "RefundFailedEscalated",
            "RefundRetried", "RefundRejected");

    private record Raised(Trigger trigger, TriggerData data) {
    }

    private final InboxGuard inbox;
    private final BookingTransitions transitions;

    public PaymentEventConsumer(InboxGuard inbox, BookingTransitions transitions) {
        this.inbox = inbox;
        this.transitions = transitions;
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP)
    public void on(ConsumerRecord<String, byte[]> record) {
        InboundEvent event = EventReader.read(record.value(), TYPES).orElse(null);
        if (event == null) {
            return;
        }
        JsonNode payload = event.envelope().payload();
        UUID bookingId = EventPayloads.uuid(payload, "bookingId");
        Raised raised = map(event.envelope().type(), payload);
        inbox.once(GROUP, event.eventId(),
                () -> transitions.apply(bookingId, raised.trigger(), raised.data().causedBy(event.eventId())));
    }

    private static Raised map(String type, JsonNode payload) {
        UUID paymentId = EventPayloads.uuid(payload, "paymentId");
        return switch (type) {
            // apply() turns a match that is not one (amount, currency, refundForced) into SETTLED_BAD
            case "PaymentSettled" -> new Raised(Trigger.SETTLED_MATCH, TriggerData.settlement(paymentId,
                    EventPayloads.number(payload, "amountPaise"), payload.path("currency").asText(),
                    payload.path("refundForced").asBoolean()));
            case "PaymentMismatched" -> new Raised(Trigger.SETTLED_BAD, TriggerData.settlement(paymentId,
                    EventPayloads.number(payload, "postedPaise"), payload.path("postedCurrency").asText(), false));
            case "PaymentFailed" -> new Raised(Trigger.PAYMENT_FAILED,
                    TriggerData.failure(paymentId, payload.path("failureCode").asText()));
            case "PaymentOutcomeUnknown" -> new Raised(Trigger.OUTCOME_UNKNOWN, TriggerData.payment(paymentId));
            case "RefundCreated" -> new Raised(Trigger.REFUND_CREATED, TriggerData.refund(paymentId, "REQUESTED", null));
            case "RefundSettled" -> new Raised(Trigger.REFUND_SETTLED, TriggerData.refund(paymentId, "SETTLED",
                    EventPayloads.number(payload, "amountPaise")));
            case "RefundUnknown" -> new Raised(Trigger.REFUND_OTHER, TriggerData.refund(paymentId, "UNKNOWN", null));
            case "RefundRetried" -> new Raised(Trigger.REFUND_OTHER, TriggerData.refund(paymentId, "PENDING", null));
            case "RefundFailedEscalated", "RefundRejected" -> new Raised(Trigger.REFUND_OTHER,
                    TriggerData.refund(paymentId, "FAILED_ESCALATED", null));
            default -> throw new IllegalStateException("unmapped type " + type);
        };
    }
}
