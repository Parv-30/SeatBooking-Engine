package dev.seatflow.booking.app;

import dev.seatflow.booking.store.CancelledShowStore;
import dev.seatflow.platform.inbox.EventReader;
import dev.seatflow.platform.inbox.InboundEvent;
import dev.seatflow.platform.inbox.InboxGuard;
import dev.seatflow.platform.inbox.InvalidMessageException;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumer group {@code booking-service-catalog}: only {@code ShowCancelled}. It records the show and nothing else; the
 * deadline sweep does the work, booking by booking, so one event never becomes one huge transaction.
 */
@Component
public class CatalogEventConsumer {

    public static final String GROUP = "booking-service-catalog";
    public static final String TOPIC = "catalog.events";
    private static final Set<String> TYPES = Set.of("ShowCancelled");

    private final InboxGuard inbox;
    private final CancelledShowStore shows;

    public CatalogEventConsumer(InboxGuard inbox, CancelledShowStore shows) {
        this.inbox = inbox;
        this.shows = shows;
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP)
    public void on(ConsumerRecord<String, byte[]> record) {
        InboundEvent event = EventReader.read(record.value(), TYPES).orElse(null);
        if (event == null) {
            return;
        }
        String showId = event.envelope().payload().path("showId").asText();
        if (!CreateBooking.SAFE_ID.matcher(showId).matches()) {
            throw new InvalidMessageException("showId is not a show id");
        }
        inbox.once(GROUP, event.eventId(), () -> shows.add(showId, event.eventId()));
    }
}
