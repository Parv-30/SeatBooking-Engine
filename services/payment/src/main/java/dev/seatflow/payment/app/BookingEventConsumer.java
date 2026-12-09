package dev.seatflow.payment.app;

import com.fasterxml.jackson.databind.JsonNode;
import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.PaymentContext;
import dev.seatflow.payment.domain.PaymentMachine;
import dev.seatflow.payment.domain.PaymentTrigger;
import dev.seatflow.payment.store.BookingFlagStore;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentRow;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.platform.inbox.EventReader;
import dev.seatflow.platform.inbox.ImpossibleEventException;
import dev.seatflow.platform.inbox.InboundEvent;
import dev.seatflow.platform.inbox.InboxGuard;
import dev.seatflow.platform.inbox.InvalidMessageException;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumer group {@code payment-service-booking} (RFC 0002 5.2): a booking that is compensating, expired or
 * failed gets its tombstone, and its payment, if any, is closed or marked for refund. The inbox row, the
 * tombstone, the payment change and the outgoing event commit together (project-rules.md invariants 7 and 8).
 */
@Component
public class BookingEventConsumer {

    public static final String GROUP = "payment-service-booking";
    public static final String TOPIC = "booking.events";
    static final String COMPENSATING = "BookingCompensating";
    static final String REFUND_REQUESTED = "RefundRequested";
    private static final Set<String> TYPES = Set.of(COMPENSATING, "BookingExpired", "BookingFailed", REFUND_REQUESTED);

    private final InboxGuard inbox;
    private final Locks locks;
    private final PaymentStore payments;
    private final BookingFlagStore flags;
    private final OutboxWriter outbox;
    private final RefundCreator refunds;

    public BookingEventConsumer(InboxGuard inbox, Locks locks, PaymentStore payments, BookingFlagStore flags,
                                OutboxWriter outbox, RefundCreator refunds) {
        this.refunds = refunds;
        this.inbox = inbox;
        this.locks = locks;
        this.payments = payments;
        this.flags = flags;
        this.outbox = outbox;
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP)
    public void on(ConsumerRecord<String, byte[]> record) {
        Optional<InboundEvent> read = EventReader.read(record.value(), TYPES);
        if (read.isEmpty()) {
            return;
        }
        InboundEvent event = read.get();
        UUID bookingId = bookingId(event);
        String type = event.envelope().type();
        if (REFUND_REQUESTED.equals(type)) {
            RefundCommand command = refundCommand(event, bookingId);
            inbox.once(GROUP, event.eventId(), () -> refund(command));
            return;
        }
        boolean compensating = COMPENSATING.equals(type);
        String reason = reason(event, type);
        inbox.once(GROUP, event.eventId(), () -> close(event, bookingId, compensating, reason));
    }

    private void close(InboundEvent event, UUID bookingId, boolean compensating, String reason) {
        locks.booking(bookingId);
        Optional<PaymentRow> row = payments.lockByBooking(bookingId);
        UUID flagPaymentId = flags.upsert(bookingId, reason, row.map(PaymentRow::paymentId).orElseGet(UUID::randomUUID));
        String causation = event.eventId().toString();
        if (row.isEmpty()) {
            if (compensating) {
                // Again for every new eventId, so a re-issued BookingCompensating is answered too.
                outbox.add(PaymentEvents.failed(flagPaymentId, bookingId, "NO_PAYMENT", causation),
                        PaymentEvents.TOPIC, flagPaymentId.toString());
            }
            return;
        }
        PaymentRow payment = row.get();
        var context = new PaymentContext("MISMATCH".equals(payment.escalationReason()),
                !payments.dbNow().isBefore(payment.payBy()), true, false, false);
        Decision decision = PaymentMachine.decide(payment.status(),
                compensating ? PaymentTrigger.BOOKING_COMPENSATING : PaymentTrigger.BOOKING_ENDED, context);
        if (decision.action() == Decision.Action.IMPOSSIBLE) {
            throw new ImpossibleEventException("booking closure in payment state " + payment.status());
        }
        if (payments.applyBookingClosed(decision, payment)) {
            outbox.add(PaymentEvents.failed(payment.paymentId(), bookingId, "BOOKING_CLOSED", causation),
                    PaymentEvents.TOPIC, payment.paymentId().toString());
        }
        if (decision.action() == Decision.Action.FLAG && decision.effect() == Decision.Effect.CREATE_REFUND_R1) {
            // SETTLED and compensating: the whole payment goes back, in this transaction. EXISTS if a refund
            // was already made, so refund_on_settle followed by BookingCompensating raises nothing.
            refunds.create(payment, RefundCommand.full(bookingId, OwedRefunds.TRIGGER, new EventContext(causation)));
        }
    }

    /** RefundRequested: Payment recomputes the policy amount; a wrong or over-cap request is recorded, not paid. */
    private void refund(RefundCommand command) {
        locks.booking(command.bookingId());
        PaymentRow payment = payments.lockByBooking(command.bookingId()).orElseThrow(
                () -> new ImpossibleEventException("refund requested for a booking without a payment"));
        refunds.create(payment, command);
    }

    private RefundCommand refundCommand(InboundEvent event, UUID bookingId) {
        JsonNode payload = event.envelope().payload();
        JsonNode amount = payload.path("amountPaise");
        JsonNode slab = payload.path("slabPercent");
        JsonNode trigger = payload.path("trigger");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() < 0 || !slab.isIntegralNumber()
                || slab.asInt(-1) < 0 || slab.asInt(-1) > 100 || !trigger.isTextual()
                || trigger.asText().isBlank() || trigger.asText().length() > 32) {
            throw new InvalidMessageException("RefundRequested has an invalid amount, slab or trigger");
        }
        return new RefundCommand(bookingId, RefundCommand.Basis.POLICY, amount.asLong(), slab.asInt(),
                trigger.asText(), new EventContext(event.eventId().toString()));
    }

    private static UUID bookingId(InboundEvent event) {
        JsonNode id = event.envelope().payload().path("bookingId");
        try {
            return UUID.fromString(id.asText());
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException("bookingId is not a UUID");
        }
    }

    private static String reason(InboundEvent event, String type) {
        JsonNode reason = event.envelope().payload().path("reason");
        return reason.isTextual() ? reason.asText() : type;
    }
}
