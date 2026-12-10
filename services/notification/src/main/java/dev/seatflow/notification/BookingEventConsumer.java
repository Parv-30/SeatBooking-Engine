package dev.seatflow.notification;

import dev.seatflow.platform.inbox.EventReader;
import dev.seatflow.platform.inbox.InboundEvent;
import dev.seatflow.platform.inbox.InboxGuard;
import dev.seatflow.platform.inbox.InvalidMessageException;
import java.util.Optional;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumer group {@code notification-service}. The inbox transaction only records that a mail is owed; sending is the
 * {@link SendWorker}'s work, so a mail failure never stalls or dead-letters a consumer (RFC 0002 section 10). A second
 * event of the same kind (a re-issued {@code BookingCompensating}, for example) changes nothing.
 */
@Component
public class BookingEventConsumer {

    public static final String GROUP = "notification-service";

    private final InboxGuard inbox;
    private final NotificationStore notifications;

    public BookingEventConsumer(InboxGuard inbox, NotificationStore notifications) {
        this.inbox = inbox;
        this.notifications = notifications;
    }

    @KafkaListener(topics = {"booking.events", "payment.events"}, groupId = GROUP)
    public void on(ConsumerRecord<String, byte[]> record) {
        Optional<InboundEvent> read = EventReader.read(record.value(), NotificationKind.BY_EVENT.keySet());
        if (read.isEmpty()) {
            return;
        }
        InboundEvent event = read.get();
        NotificationKind kind = NotificationKind.BY_EVENT.get(event.envelope().type());
        UUID bookingId;
        try {
            bookingId = UUID.fromString(event.envelope().payload().path("bookingId").asText());
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException("bookingId is not a UUID");
        }
        inbox.once(GROUP, event.eventId(), () -> notifications.add(bookingId, kind,
                event.envelope().correlationId(), event.envelope().traceId()));
    }
}
